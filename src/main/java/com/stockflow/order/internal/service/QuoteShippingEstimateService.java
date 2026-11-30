package com.stockflow.order.internal.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.order.internal.entity.QuoteShippingEstimateJpaEntity;
import com.stockflow.order.internal.repository.QuoteShippingEstimateJpaRepository;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.order.spi.QuoteShippingEstimator.VehicleOption;
import com.stockflow.product.api.CustomerSkus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The Sales shipping estimate of a quote (HOP-DONG-API-2 SE; QUYET-DINH C4): how many cartons, m³ and kg a quote's lines
 * make, and how many vehicles of each of the active vehicle types likely to cost least they would fill, the cheapest
 * first (QUYET-DINH B9) - a figure Sales price the shipping of an offer with, never a plan and never shown to the
 * customer.
 *
 * <p><b>Cartons from the catalogue, never from the client.</b> Each line's carton is its SKU's one carton unit
 * ({@link UomConversion#cartonOf}) as {@link UomConversionService#conversionsOf} answers it - which works for a customer's
 * SKU no order has named yet. A line that cannot be measured is left out and named with its reason ({@code UNKNOWN_SKU},
 * {@code NO_CARTON}, {@code NO_CARTON_SIZE}); the rest is still worked out. The totals are those of the lines that
 * can be measured.</p>
 *
 * <p><b>Vehicles</b> ({@link #vehicles}) go to fulfillment through {@link QuoteShippingEstimator}, which plans for
 * seconds: no transaction is open meanwhile ({@link Propagation#NOT_SUPPORTED}), the quote is read before in a short
 * read-only transaction and the on-demand row written after in a short one. With several planned batches, one even
 * batch (each line's cartons divided by the batches, rounded up) is estimated beside the whole quote, at the same time.</p>
 *
 * <p><b>Snapshots</b> ({@link #recordAtSend}): what was sent is kept with the vehicles Sales asked for on exactly those
 * lines and batches - matched by {@link #fingerprint} - or none, and it never refuses a send.</p>
 *
 * <p><b>Whose quote.</b> Storing an estimate on a quote (SE2 with a quote) and reading a quote's estimates (SE3) ask the
 * same question as every other quote step (14 BR-25, {@link CustomerOwnership#requireMayActFor}): the record of "the
 * estimate this price was based on" must not name someone who could not act for the customer. SE2 without a quote
 * stores nothing and asks nothing.</p>
 */
@Service
public class QuoteShippingEstimateService implements QuoteShippingSnapshots {

    /** More cartons than an estimate places at once (the planner's box cap, {@code EstimateCartons.MAX_BOXES}). */
    static final int MAX_CARTONS = 3000;

    /** Why a line was left out of the estimate. */
    public enum MissingReason {
        /** No such SKU: neither the customer's nor the catalogue's. */
        UNKNOWN_SKU,
        /** The SKU has no single carton unit (kltn-docs 01 BR-03). */
        NO_CARTON,
        /** Its carton lacks a length, width, height or weight. */
        NO_CARTON_SIZE
    }

    /** A quote line as the estimate reads it: the SKU and its cartons. */
    public record Line(String sku, int cartons) {
    }

    /** @param estimable false: the line was left out, its reason in {@link Totals#missing()} */
    public record LineTotal(String sku, int cartons, BigDecimal volumeM3, BigDecimal weightKg, boolean estimable) {
    }

    public record Missing(String sku, MissingReason reason) {
    }

    /**
     * The figures of the lines that can be measured: m³ to three decimals, kg to one. The cartons are counted in
     * {@code long}: the cap is checked on a sum that cannot wrap round (BE-2 review S2-1).
     */
    public record Totals(long cartons, BigDecimal volumeM3, BigDecimal weightKg, List<LineTotal> lines,
                         List<Missing> missing) {
    }

    /** The figures of one even batch. */
    public record BatchTotals(int cartons, BigDecimal volumeM3, BigDecimal weightKg) {
    }

    /**
     * The vehicles of an estimate.
     *
     * @param estimateId null when nothing was stored (no quote yet, or {@code cutOff})
     * @param perBatch   one even batch's options, only with more than one planned batch
     * @param cutOff     every option of the whole quote, or of the even batch, timed out: the answer is returned for
     *                   what it is but not stored - it carries no figure to price with, and a send must not keep it
     */
    public record Vehicles(UUID estimateId, UUID quoteId, int plannedDeliveryBatches, Totals totals,
                           List<VehicleOption> whole, List<VehicleOption> perBatch, BatchTotals perBatchTotals,
                           Instant computedAt, String computedByName, boolean cutOff) {
    }

    /** What was kept when a revision was sent; {@code whole} and {@code perBatch} null when no estimate matched. */
    public record Snapshot(int revision, int plannedDeliveryBatches, Totals totals, List<VehicleOption> whole,
                           List<VehicleOption> perBatch, Instant sentAt, String sentByName) {
    }

    /** A quote's estimates: the latest asked on demand, and those kept at each send, newest first. */
    public record Estimates(Vehicles latestOnDemand, List<Snapshot> sent) {
    }

    /** One even batch as stored: its totals and its options. */
    record PerBatch(BatchTotals totals, List<VehicleOption> options) {
    }

    /** A line with its carton measured, or why it could not be. */
    private record Measured(String sku, int cartons, UomConversion carton, MissingReason missing) {
    }

    private static final TypeReference<List<VehicleOption>> OPTIONS = new TypeReference<>() { };
    private static final TypeReference<List<Missing>> MISSING = new TypeReference<>() { };

    private final QuoteShippingEstimateJpaRepository estimates;
    private final UomConversionService units;
    private final CustomerSkus customerSkus;
    private final QuoteShippingEstimator estimator;
    private final IdentityService identities;
    private final CustomerOwnership ownership;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate reads;
    private final TransactionTemplate writes;
    /** Runs the even batch's estimate beside the whole quote's; it only waits on fulfillment's own pool. */
    private final ExecutorService beside = Executors.newVirtualThreadPerTaskExecutor();

    QuoteShippingEstimateService(QuoteShippingEstimateJpaRepository estimates, UomConversionService units,
                                 CustomerSkus customerSkus, QuoteShippingEstimator estimator,
                                 IdentityService identities, CustomerOwnership ownership, ObjectMapper json,
                                 Clock clock, PlatformTransactionManager transactionManager) {
        this.estimates = estimates;
        this.units = units;
        this.customerSkus = customerSkus;
        this.estimator = estimator;
        this.identities = identities;
        this.ownership = ownership;
        this.json = json;
        this.clock = clock;
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
        this.writes = new TransactionTemplate(transactionManager);
    }

    // ---- SE1 --------------------------------------------------------------------------------------------------------

    /** SE1: the instant figures of the lines; nothing is planned and nothing stored. */
    @Transactional(readOnly = true)
    public Totals totals(List<Line> lines) {
        return totalsOf(measure(lines));
    }

    // ---- SE2 --------------------------------------------------------------------------------------------------------

    /**
     * SE2: the vehicles of the lines, the whole quote and - with more than one planned batch - one even batch. With a
     * quote the answer is stored as its ON_DEMAND estimate of the quote's current revision, for a caller who may act
     * for its customer; without one (a quote being drawn up) nothing is stored. An answer {@link Vehicles#cutOff cut
     * off} in every option of a set is returned but not stored (BE-2 review m1): it would become the quote's latest
     * estimate, and the send's snapshot, with no figure in it.
     *
     * @param plannedDeliveryBatches null: one
     * @throws BusinessException {@code NOT_FOUND} (no such quote), {@code CUSTOMER_OWNED_BY_OTHER_SALES} (the quote's
     *         customer is another salesperson's), {@code QUOTE_SHIPPING_ESTIMATE_NOTHING_ESTIMABLE},
     *         {@code QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS}, {@code QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE}
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Vehicles vehicles(CurrentUser user, UUID quoteId, Integer plannedDeliveryBatches, List<Line> lines) {
        int batches = plannedDeliveryBatches == null ? 1 : plannedDeliveryBatches;
        Integer revision = quoteId == null ? null : reads.execute(s -> mayActOn(user, quoteId).getRevision());
        List<Measured> measured = reads.execute(s -> measure(lines));
        Totals totals = totalsOf(measured);
        List<Measured> estimable = measured.stream().filter(m -> m.missing() == null).toList();
        if (estimable.isEmpty()) {
            throw new BusinessException(ErrorCode.QUOTE_SHIPPING_ESTIMATE_NOTHING_ESTIMABLE, "No line has a carton "
                    + "with a size and weight to estimate");
        }
        if (totals.cartons() > MAX_CARTONS) {
            throw new BusinessException(ErrorCode.QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS, "The lines make "
                    + totals.cartons() + " cartons; an estimate places at most " + MAX_CARTONS);
        }
        List<Measured> batch = batches > 1 ? evenBatch(estimable, batches) : null;
        List<VehicleOption> perBatch = null;
        List<VehicleOption> whole;
        if (batch == null) {
            whole = estimator.estimate(cartons(estimable));
        } else {
            // Both sets at once: fulfillment plans every type of each in parallel, so this takes the time of one.
            CompletableFuture<List<VehicleOption>> ofBatch = CompletableFuture.supplyAsync(
                    () -> estimator.estimate(cartons(batch)), beside);
            whole = estimator.estimate(cartons(estimable));
            perBatch = join(ofBatch);
        }
        BatchTotals perBatchTotals = batch == null ? null : batchTotals(batch);
        Instant now = clock.instant();
        boolean cutOff = allTimedOut(whole) || perBatch != null && allTimedOut(perBatch);
        UUID estimateId = null;
        if (quoteId != null && !cutOff) {
            QuoteShippingEstimateJpaEntity row = new QuoteShippingEstimateJpaEntity(Identifiers.newId(), quoteId,
                    revision, QuoteShippingEstimateJpaEntity.ON_DEMAND, fingerprint(batches, linesOf(measured)),
                    batches, Math.toIntExact(totals.cartons()), totals.volumeM3(), totals.weightKg(),
                    json.valueToTree(totals.missing()),
                    json.valueToTree(whole), perBatch == null ? null
                            : json.valueToTree(new PerBatch(perBatchTotals, perBatch)), user.userId(), now);
            estimateId = writes.execute(s -> estimates.saveAndFlush(row).getId());
        }
        return new Vehicles(estimateId, quoteId, batches, totals, whole, perBatch, perBatchTotals, now,
                identities.displayNames(List.of(user.userId())).get(user.userId()), cutOff);
    }

    /** Whether no option of the set was planned in time: nothing in it to price with. */
    private static boolean allTimedOut(List<VehicleOption> options) {
        return !options.isEmpty() && options.stream().allMatch(VehicleOption::timedOut);
    }

    /**
     * The quote's head, once the caller is allowed on it (14 BR-25), in the caller's read-only transaction.
     *
     * @throws BusinessException {@code NOT_FOUND}; {@code CUSTOMER_OWNED_BY_OTHER_SALES}
     */
    private QuoteShippingEstimateJpaRepository.QuoteHead mayActOn(CurrentUser user, UUID quoteId) {
        QuoteShippingEstimateJpaRepository.QuoteHead head = estimates.headOf(quoteId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No quote " + quoteId));
        ownership.requireMayActFor(user, head.getCustomerId());
        return head;
    }

    private static List<VehicleOption> join(CompletableFuture<List<VehicleOption>> future) {
        try {
            return future.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw e;
        }
    }

    /** One even batch: each line's cartons over the batches, rounded up (a batch never carries part of a carton). */
    static List<Measured> evenBatch(List<Measured> lines, int batches) {
        return lines.stream().map(m -> new Measured(m.sku(), (m.cartons() + batches - 1) / batches, m.carton(),
                m.missing())).toList();
    }

    private static List<QuoteShippingEstimator.Carton> cartons(List<Measured> lines) {
        return lines.stream().map(m -> new QuoteShippingEstimator.Carton(m.sku(), mm(m.carton().lengthCm()),
                mm(m.carton().widthCm()), mm(m.carton().heightCm()), m.carton().weightKg(), m.cartons())).toList();
    }

    private static int mm(BigDecimal cm) {
        return cm.movePointRight(1).setScale(0, RoundingMode.HALF_UP).intValueExact();
    }

    // ---- SE3 --------------------------------------------------------------------------------------------------------

    /**
     * SE3: the quote's latest on-demand estimate and what was kept at each send, newest first, in a fixed number of
     * statements whatever their number - to a caller who may act for the quote's customer (14 BR-25). A stored
     * estimate keeps the totals and what was missing, not each line's figures: its {@code totals.lines} is empty.
     *
     * @throws BusinessException {@code NOT_FOUND} for no such quote; {@code CUSTOMER_OWNED_BY_OTHER_SALES}
     */
    @Transactional(readOnly = true)
    public Estimates estimates(CurrentUser user, UUID quoteId) {
        mayActOn(user, quoteId);
        QuoteShippingEstimateJpaEntity onDemand = estimates.findFirstByQuoteIdAndKindOrderByComputedAtDescIdDesc(
                quoteId, QuoteShippingEstimateJpaEntity.ON_DEMAND).orElse(null);
        List<QuoteShippingEstimateJpaEntity> sent = estimates.findAllByQuoteIdAndKindOrderByComputedAtDescIdDesc(
                quoteId, QuoteShippingEstimateJpaEntity.SENT);
        Set<UUID> people = new LinkedHashSet<>();
        if (onDemand != null) {
            people.add(onDemand.getComputedBy());
        }
        sent.forEach(row -> people.add(row.getComputedBy()));
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identities.displayNames(people);
        Vehicles latest = onDemand == null ? null : vehicles(onDemand, names.get(onDemand.getComputedBy()));
        return new Estimates(latest, sent.stream().map(row -> snapshot(row, names.get(row.getComputedBy())))
                .toList());
    }

    private Vehicles vehicles(QuoteShippingEstimateJpaEntity row, String computedByName) {
        PerBatch perBatch = perBatch(row);
        return new Vehicles(row.getId(), row.getQuoteId(), row.getPlannedDeliveryBatches(), storedTotals(row),
                options(row.getWholeVehicles()), perBatch == null ? null : perBatch.options(),
                perBatch == null ? null : perBatch.totals(), row.getComputedAt(), computedByName, false);
    }

    private Snapshot snapshot(QuoteShippingEstimateJpaEntity row, String sentByName) {
        PerBatch perBatch = perBatch(row);
        return new Snapshot(row.getRevision(), row.getPlannedDeliveryBatches(), storedTotals(row),
                options(row.getWholeVehicles()), perBatch == null ? null : perBatch.options(), row.getComputedAt(),
                sentByName);
    }

    private Totals storedTotals(QuoteShippingEstimateJpaEntity row) {
        List<Missing> missing = row.getMissing() == null || row.getMissing().isNull() ? List.of()
                : json.convertValue(row.getMissing(), MISSING);
        return new Totals(row.getCartons(), row.getVolumeM3(), row.getWeightKg(), List.of(), missing);
    }

    private List<VehicleOption> options(JsonNode node) {
        return node == null || node.isNull() ? null : json.convertValue(node, OPTIONS);
    }

    private PerBatch perBatch(QuoteShippingEstimateJpaEntity row) {
        JsonNode node = row.getPerBatchVehicles();
        return node == null || node.isNull() ? null : json.convertValue(node, PerBatch.class);
    }

    // ---- at send ----------------------------------------------------------------------------------------------------

    /**
     * {@inheritDoc}
     *
     * <p>The totals are worked out from the lines sent, whatever can be measured, the rest named as missing. The
     * vehicles are copied from the latest on-demand estimate of the quote made for exactly these lines and planned
     * batches, whatever its revision (BE-2 review m6): the fingerprint alone says the figures are of these cartons, so a
     * revision re-sent with its lines unchanged - a new validity or price - keeps the vehicles Sales asked for on an
     * earlier one. None matching - Sales never asked, or changed a line or the batches since - leaves them null rather
     * than show vehicles of other cartons. A planned batch count outside 1..20 is kept as one: the snapshot must not
     * refuse the send A10's validation already let through.</p>
     */
    @Override
    @Transactional
    public void recordAtSend(UUID quoteId, int revision, Integer plannedDeliveryBatches, List<SentLine> lines,
                             UUID sentBy, Instant sentAt) {
        int batches = plannedDeliveryBatches == null || plannedDeliveryBatches < 1 || plannedDeliveryBatches > 20 ? 1
                : plannedDeliveryBatches;
        List<Measured> measured = measure(lines == null ? List.of()
                : lines.stream().map(l -> new Line(l.sku(), l.cartons())).toList());
        Totals totals = totalsOf(measured);
        String fingerprint = fingerprint(batches, linesOf(measured));
        QuoteShippingEstimateJpaEntity asked = estimates
                .findFirstByQuoteIdAndKindAndLinesFingerprintOrderByComputedAtDescIdDesc(quoteId,
                        QuoteShippingEstimateJpaEntity.ON_DEMAND, fingerprint)
                .orElse(null);
        estimates.saveAndFlush(new QuoteShippingEstimateJpaEntity(Identifiers.newId(), quoteId, revision,
                QuoteShippingEstimateJpaEntity.SENT, fingerprint, batches, Math.toIntExact(totals.cartons()),
                totals.volumeM3(),
                totals.weightKg(), json.valueToTree(totals.missing()),
                asked == null ? null : asked.getWholeVehicles(),
                asked == null ? null : asked.getPerBatchVehicles(), sentBy, sentAt));
    }

    // ---- the figures ------------------------------------------------------------------------------------------------

    /**
     * The fingerprint of a set of lines and planned batches: the lowercase hex SHA-256 of the batches, then each line
     * as {@code sku|cartons}, sorted by SKU, one per line. Whatever order Sales typed the lines in, the same lines
     * match.
     */
    public static String fingerprint(int plannedDeliveryBatches, Collection<Line> lines) {
        StringBuilder text = new StringBuilder().append(plannedDeliveryBatches);
        lines.stream().sorted(Comparator.comparing(Line::sku).thenComparingInt(Line::cartons))
                .forEach(l -> text.append('\n').append(l.sku()).append('|').append(l.cartons()));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    private static List<Line> linesOf(List<Measured> measured) {
        return measured.stream().map(m -> new Line(m.sku(), m.cartons())).toList();
    }

    /**
     * Each line's carton, in two reads for all lines: the cartons of every SKU, then - only for SKUs with none - whether
     * the SKU is a customer's at all. A SKU that is not even well formed is unknown.
     */
    private List<Measured> measure(List<Line> lines) {
        List<String> codes = lines.stream().map(l -> code(l.sku())).toList();
        List<Sku> known = codes.stream().filter(Objects::nonNull).distinct().map(Sku::new).toList();
        Map<String, List<UomConversion>> declared = known.isEmpty() ? Map.of() : units.conversionsOf(known);
        List<String> without = known.stream().map(Sku::code).filter(c -> !declared.containsKey(c)).toList();
        Set<String> customers = without.isEmpty() ? Set.of() : customerSkus.findAll(without).keySet();
        List<Measured> out = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String code = codes.get(i);
            String sku = code != null ? code : Objects.requireNonNullElse(lines.get(i).sku(), "");
            int cartons = lines.get(i).cartons();
            if (code == null || !declared.containsKey(code) && !customers.contains(code)) {
                out.add(new Measured(sku, cartons, null, MissingReason.UNKNOWN_SKU));
                continue;
            }
            UomConversion carton = UomConversion.cartonOf(declared.getOrDefault(code, List.of())).orElse(null);
            if (carton == null) {
                out.add(new Measured(sku, cartons, null, MissingReason.NO_CARTON));
            } else if (!measured(carton)) {
                out.add(new Measured(sku, cartons, null, MissingReason.NO_CARTON_SIZE));
            } else {
                out.add(new Measured(sku, cartons, carton, null));
            }
        }
        return out;
    }

    /** The SKU as the catalogue keeps it, or null when it is no SKU at all. */
    private static String code(String sku) {
        try {
            return sku == null ? null : new Sku(sku).code();
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    /** Every size and the weight, positive: what the planner needs of a carton. */
    private static boolean measured(UomConversion c) {
        return positive(c.lengthCm()) && positive(c.widthCm()) && positive(c.heightCm()) && positive(c.weightKg())
                && c.lengthCm().movePointRight(1).setScale(0, RoundingMode.HALF_UP).signum() > 0
                && c.widthCm().movePointRight(1).setScale(0, RoundingMode.HALF_UP).signum() > 0
                && c.heightCm().movePointRight(1).setScale(0, RoundingMode.HALF_UP).signum() > 0;
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    private static Totals totalsOf(List<Measured> measured) {
        long cartons = 0;
        BigDecimal volume = BigDecimal.ZERO;
        BigDecimal weight = BigDecimal.ZERO;
        List<LineTotal> lines = new ArrayList<>();
        List<Missing> missing = new ArrayList<>();
        for (Measured m : measured) {
            if (m.missing() != null) {
                lines.add(new LineTotal(m.sku(), m.cartons(), null, null, false));
                missing.add(new Missing(m.sku(), m.missing()));
                continue;
            }
            BigDecimal v = volumeM3(m);
            BigDecimal w = m.carton().weightKg().multiply(BigDecimal.valueOf(m.cartons()));
            lines.add(new LineTotal(m.sku(), m.cartons(), v.setScale(3, RoundingMode.HALF_UP),
                    w.setScale(1, RoundingMode.HALF_UP), true));
            cartons += m.cartons();
            volume = volume.add(v);
            weight = weight.add(w);
        }
        return new Totals(cartons, volume.setScale(3, RoundingMode.HALF_UP), weight.setScale(1, RoundingMode.HALF_UP),
                List.copyOf(lines), List.copyOf(missing));
    }

    private static BatchTotals batchTotals(List<Measured> batch) {
        Totals t = totalsOf(batch);
        return new BatchTotals(Math.toIntExact(t.cartons()), t.volumeM3(), t.weightKg());
    }

    /** A line's m³: its carton's cm³ over a million, times its cartons, unrounded. */
    private static BigDecimal volumeM3(Measured m) {
        UomConversion c = m.carton();
        return c.lengthCm().multiply(c.widthCm()).multiply(c.heightCm()).multiply(BigDecimal.valueOf(m.cartons()))
                .movePointLeft(6);
    }
}
