package com.stockflow.order.internal.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.common.domain.GeoPoint;
import com.stockflow.order.internal.domain.FreightBudgetMath;
import com.stockflow.order.internal.domain.FreightDistancePricing;
import com.stockflow.order.internal.domain.QuoteDeliveryAddress;
import com.stockflow.order.internal.entity.QuoteShippingEstimateJpaEntity;
import com.stockflow.order.internal.repository.QuoteShippingEstimateJpaRepository;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.order.spi.QuoteShippingEstimator.VehicleOption;
import com.stockflow.order.internal.service.CartonMeasures.Measured;
import com.stockflow.product.api.CustomerSkus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/**
 * The Sales shipping estimates of a quote: the vehicle estimate of role screens wave 2 (HOP-DONG-API-2 SE; QUYET-DINH
 * C4) and the estimate a quote is sent with - its cartons per delivery batch and the shipping fee by distance band x m3
 * (pricing plan 2026-12-03 section 2). Staff figures, never shown to the customer.
 *
 * <p><b>No vehicle budget</b> (owner decision 2026-12-05): the quote's estimate no longer plans vehicles nor prices them
 * with a contingency; it writes {@code DISTANCE} rows. The {@code BUDGET} rows written before stay, read for what this
 * service still keeps of them - their lines, their fee by distance and, on a SENT one, the fee and surcharges it went
 * out with - and an on-demand one still matches a send of exactly its offer ({@link #MATCHABLE}), so no quote estimated
 * before is blocked; none of the vehicle budget's figures is read.</p>
 *
 * <p><b>Cartons from the catalogue, never from the client.</b> Each line's carton is its SKU's one carton unit
 * ({@code UomConversion.cartonOf}, measured by {@link CartonMeasures}) as {@link UomConversionService#conversionsOf}
 * answers it - which works for a customer's SKU no order has named yet. A line that cannot be measured is left out and
 * named with its reason ({@code UNKNOWN_SKU}, {@code NO_CARTON}, {@code NO_CARTON_SIZE}); the rest is still worked
 * out.</p>
 *
 * <p><b>Vehicles</b> ({@link #vehicles}, deprecated for new clients) go to fulfillment through
 * {@link QuoteShippingEstimator} and plan for seconds; the fee by distance ({@link QuoteShippingFeeEstimateService}) may
 * ask Goong for the road distance. Neither holds a transaction meanwhile: the quote is read before in a short read-only
 * transaction and the on-demand row written after in a short one.</p>
 *
 * <p><b>The snapshot at send</b> ({@link #recordAtSend}): a quote is sent only with an estimate made for exactly the
 * offer - the origin warehouse, the address, the batches and every line's cartons per batch, matched by
 * {@link #budgetFingerprint} - under the shipping fee policy and from the departure point in force, so the fee by
 * distance and the surcharges Sales set are kept together, append-only (VC-14, KE-HOACH A.4). No match refuses the send
 * ({@code QUOTE_SHIPPING_ESTIMATE_STALE}); estimating again answers it.</p>
 *
 * <p><b>Whose quote.</b> Storing an estimate on a quote and reading a quote's estimates ask the same question as every
 * other quote step (14 BR-25, {@link CustomerOwnership#requireMayActFor}).</p>
 */
@Service
public class QuoteShippingEstimateService implements QuoteShippingSnapshots, QuoteShippingFeeDetails {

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
     *                   what it is but not stored - it carries no figure to price with
     */
    public record Vehicles(UUID estimateId, UUID quoteId, int plannedDeliveryBatches, Totals totals,
                           List<VehicleOption> whole, List<VehicleOption> perBatch, BatchTotals perBatchTotals,
                           Instant computedAt, String computedByName, boolean cutOff) {
    }

    // ---- the estimate a quote is sent with (§1.3, §1.8, §3.3 Q3; pricing plan 2026-12-03 section 2) -----------------

    /**
     * One carton line of an estimate, as the {@code line_budgets} JSON keeps it. The JSON of a {@code BUDGET} row
     * written before 2026-12-05 also carries the vehicle budget's share of the line; it is not read any more, hence
     * {@code ignoreUnknown}.
     *
     * @param cartonVolumeM3 one carton's m³, unrounded; null when it cannot be measured
     * @param suggestedSurchargePerCarton the distance fee shared by volume, whole VND per carton, rounded up: what Sales
     *                    may type as the line's shipping surcharge (pricing round 2 item 4); null when the distance fee
     *                    was not priced or the line cannot be measured
     */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record LineBudget(String sku, int cartons, List<Integer> batchCartons, BigDecimal cartonVolumeM3,
                             BigDecimal volumeM3, boolean estimable, String missingReason,
                             BigDecimal suggestedSurchargePerCarton) {

        LineBudget withSuggestion(BigDecimal suggested) {
            return new LineBudget(sku, cartons, batchCartons, cartonVolumeM3, volumeM3, estimable, missingReason,
                    suggested);
        }
    }

    /** One line's surcharge as it was sent (VC-2). */
    public record SentSurcharge(String sku, int cartons, BigDecimal surchargePerCarton, BigDecimal lineFee) {
    }

    /**
     * An estimate of the offer's shipping (Q3, and the {@code latestBudget} of Q4).
     *
     * @param estimateId  null when nothing was stored (no quote named)
     * @param suggestedFee {@code sum of s_i x c_i} over the lines with a suggestion; null when none has one
     * @param fingerprint the v3 fingerprint of what was estimated: a send matches it
     * @param distanceFreight the fee by distance; null only when no policy was wired (a unit test)
     */
    public record FeeEstimate(UUID estimateId, UUID quoteId, Instant computedAt, String computedByName,
                              UUID originWarehouseId, String deliveryProvinceCode, Totals totals,
                              List<LineBudget> lines, BigDecimal suggestedFee, String fingerprint,
                              DistanceFreight distanceFreight) {
    }

    /** Freight status of a band chosen by hand (pricing plan section 2). */
    public static final String BAND_BY_HAND = "BAND_BY_HAND";

    /** Freight status when a line cannot be measured: not priced, its SKUs named (pricing round 2 item 5). */
    public static final String INCOMPLETE = "INCOMPLETE";

    /**
     * The shipping fee by distance band x m3 (pricing plan 2026-12-03 section 2, formula 2.1): what the quote suggests
     * the customer pays for carriage.
     *
     * @param policyId        the policy version priced under ({@code policyVersionNo})
     * @param status          {@code ROAD}, {@code BAND_BY_HAND}, or why nothing was priced: {@code NO_ORIGIN},
     *                        {@code NO_DESTINATION}, {@code UNAVAILABLE} (no distance and no band chosen),
     *                        {@code NOTHING_ESTIMABLE} (a batch with no carton that can be measured)
     * @param km              the road distance; {@code ROAD} only
     * @param batches         each batch's m3 and fee; empty when not priced
     * @param fee             the sum of the batches' fees, whole VND excl. VAT; null when not priced
     * @param suggestedSurchargePerCarton per SKU, the fee shared out by volume and rounded up to whole VND per carton,
     *                        what Sales may type as each line's shipping surcharge; empty when not priced
     * @param unmeasuredSkus  the SKUs whose carton cannot be measured (status {@code INCOMPLETE}); empty when none
     * @param bands           the bands of the policy in force, so Sales may choose one by hand without the settings
     *                        permission (BO note 2026-12-03)
     */
    public record DistanceFreight(UUID policyId, int policyVersionNo, String status, BigDecimal km, String bandCode,
                                  boolean bandChosenByHand, List<FreightDistancePricing.BatchFee> batches,
                                  BigDecimal fee, Map<String, BigDecimal> suggestedSurchargePerCarton,
                                  List<String> unmeasuredSkus,
                                  List<com.stockflow.order.internal.domain.FreightDistancePolicy.Band> bands) {

        public DistanceFreight {
            unmeasuredSkus = unmeasuredSkus == null ? List.of() : List.copyOf(unmeasuredSkus);
            bands = bands == null ? List.of() : List.copyOf(bands);
        }
    }

    /**
     * What was kept when a revision was sent. A VEHICLES row ({@code method}) has {@code whole} and {@code perBatch}
     * (null when no estimate matched); a DISTANCE row - or a BUDGET row sent before 2026-12-05 - has its lines, the fee
     * sent and each line's surcharge.
     */
    public record Snapshot(int revision, int plannedDeliveryBatches, Totals totals, List<VehicleOption> whole,
                           List<VehicleOption> perBatch, Instant sentAt, String sentByName, String method,
                           List<LineBudget> lines, BigDecimal shippingFee, List<SentSurcharge> surcharges) {
    }

    /**
     * A quote's estimates: the latest vehicle estimate asked on demand, the latest estimate a send can match, and
     * those kept at each send, newest first.
     */
    public record Estimates(Vehicles latestOnDemand, List<Snapshot> sent, FeeEstimate latestBudget) {
    }

    /** One even batch as stored: its totals and its options. */
    record PerBatch(BatchTotals totals, List<VehicleOption> options) {
    }

    private static final TypeReference<List<VehicleOption>> OPTIONS = new TypeReference<>() { };
    private static final TypeReference<List<Missing>> MISSING = new TypeReference<>() { };
    private static final TypeReference<List<LineBudget>> LINE_BUDGETS = new TypeReference<>() { };
    private static final TypeReference<List<SentSurcharge>> SURCHARGES = new TypeReference<>() { };
    private static final TypeReference<List<FreightDistancePricing.BatchFee>> FREIGHT_BATCHES =
            new TypeReference<>() { };

    private final QuoteShippingEstimateJpaRepository estimates;
    private final CartonMeasures measures;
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
        this.measures = new CartonMeasures(units, customerSkus);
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
     * SE2, deprecated since the budget (HOP-DONG-API §3.3 Q3): the vehicles of the lines, the whole quote and - with
     * more than one planned batch - one even batch. With a quote the answer is stored as its ON_DEMAND estimate of
     * method VEHICLES, for a caller who may act for its customer; its fingerprint is the old one and never matches a
     * send. An answer {@link Vehicles#cutOff cut off} in every option of a set is returned but not stored (BE-2 review
     * m1).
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
    QuoteShippingEstimateJpaRepository.QuoteHead mayActOn(CurrentUser user, UUID quoteId) {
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
        return CartonMeasures.cartons(lines);
    }

    // ---- SE3 / Q4 ---------------------------------------------------------------------------------------------------

    /**
     * SE3 / Q4: the quote's latest on-demand vehicle estimate, its latest estimate by distance, and what was kept at
     * each send, newest first, in a fixed number of statements whatever their number - to a caller who may act for the
     * quote's customer (14 BR-25). A stored estimate keeps the totals and what was missing, not each line's figures:
     * its {@code totals.lines} is empty (the budget's lines carry their own).
     *
     * @throws BusinessException {@code NOT_FOUND} for no such quote; {@code CUSTOMER_OWNED_BY_OTHER_SALES}
     */
    @Transactional(readOnly = true)
    public Estimates estimates(CurrentUser user, UUID quoteId) {
        mayActOn(user, quoteId);
        QuoteShippingEstimateJpaEntity onDemand = estimates
                .findFirstByQuoteIdAndKindAndMethodOrderByComputedAtDescIdDesc(quoteId,
                        QuoteShippingEstimateJpaEntity.ON_DEMAND, QuoteShippingEstimateJpaEntity.VEHICLES)
                .orElse(null);
        QuoteShippingEstimateJpaEntity budget = estimates
                .findFirstByQuoteIdAndKindAndMethodInOrderByComputedAtDescIdDesc(quoteId,
                        QuoteShippingEstimateJpaEntity.ON_DEMAND, MATCHABLE)
                .orElse(null);
        List<QuoteShippingEstimateJpaEntity> sent = estimates.findAllByQuoteIdAndKindOrderByComputedAtDescIdDesc(
                quoteId, QuoteShippingEstimateJpaEntity.SENT);
        Set<UUID> people = new LinkedHashSet<>();
        if (onDemand != null) {
            people.add(onDemand.getComputedBy());
        }
        if (budget != null) {
            people.add(budget.getComputedBy());
        }
        sent.forEach(row -> people.add(row.getComputedBy()));
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identities.displayNames(people);
        Vehicles latest = onDemand == null ? null : vehicles(onDemand, names.get(onDemand.getComputedBy()));
        return new Estimates(latest, sent.stream().map(row -> snapshot(row, names.get(row.getComputedBy())))
                .toList(), budget == null ? null : feeEstimate(budget, names.get(budget.getComputedBy())));
    }

    private Vehicles vehicles(QuoteShippingEstimateJpaEntity row, String computedByName) {
        PerBatch perBatch = perBatch(row);
        return new Vehicles(row.getId(), row.getQuoteId(), row.getPlannedDeliveryBatches(), storedTotals(row),
                options(row.getWholeVehicles()), perBatch == null ? null : perBatch.options(),
                perBatch == null ? null : perBatch.totals(), row.getComputedAt(), computedByName, false);
    }

    /** A stored estimate row read back as the answer it was (its lines from the JSON). */
    FeeEstimate feeEstimate(QuoteShippingEstimateJpaEntity row, String computedByName) {
        List<LineBudget> lines = lineBudgets(row);
        return new FeeEstimate(row.getId(), row.getQuoteId(), row.getComputedAt(), computedByName,
                row.getOriginWarehouseId(), row.getDeliveryProvinceCode(), storedTotals(row), lines,
                suggestedFeeOf(lines), row.getLinesFingerprint(), distanceFreight(row, lines));
    }

    /** The shipping fee by distance a row kept; null on a row written before it was priced (pricing plan section 2). */
    DistanceFreight distanceFreight(QuoteShippingEstimateJpaEntity row, List<LineBudget> lines) {
        java.util.function.Supplier<List<com.stockflow.order.internal.domain.FreightDistancePolicy.Band>> bands =
                bandsInForce;
        if (row.getFreightStatus() == null) {
            return null;
        }
        List<FreightDistancePricing.BatchFee> batches = row.getFreightBatches() == null
                || row.getFreightBatches().isNull() ? List.of()
                : json.convertValue(row.getFreightBatches(), FREIGHT_BATCHES);
        BigDecimal fee = wholeOrNull(row.getFreightFee());
        return new DistanceFreight(row.getFreightPolicyId(), row.getFreightPolicyVersion(), row.getFreightStatus(),
                row.getFreightKm(), row.getFreightBandCode(), BAND_BY_HAND.equals(row.getFreightStatus()), batches, fee,
                suggestedPerCarton(fee, lines), storedTotals(row).missing().stream().map(m -> m.sku()).distinct()
                        .toList(), bands == null ? List.of() : bands.get());
    }

    /** Pricing round 2 item 5: the SKUs of the lines whose carton cannot be measured, once each, in line order. */
    static List<String> unmeasuredSkus(List<Measured> measured) {
        return measured.stream().filter(m -> m.missing() != null).map(Measured::sku).distinct().toList();
    }

    /** The bands of a policy, for Sales choosing one by hand (BO note 2026-12-03). */
    static List<com.stockflow.order.internal.domain.FreightDistancePolicy.Band> bandsOf(
            com.stockflow.order.internal.domain.FreightDistancePolicy policy) {
        return policy == null ? List.of() : policy.bands();
    }

    /** Pricing round 2 item 4: each line's suggestion from the distance fee ({@link #suggestedPerCarton}). */
    static List<LineBudget> withDistanceSuggestions(List<LineBudget> lines, BigDecimal distanceFee) {
        Map<String, BigDecimal> suggested = suggestedPerCarton(distanceFee, lines);
        return lines.stream().map(l -> l.withSuggestion(l.estimable() ? suggested.get(l.sku()) : null)).toList();
    }

    /**
     * {@code sum of s_i x c_i} over the lines with a suggestion (by distance, item 4): what the shipping fee comes to
     * when Sales take every suggestion; null when no line has one.
     */
    static BigDecimal suggestedFeeOf(List<LineBudget> lines) {
        if (lines.stream().noneMatch(l -> l.suggestedSurchargePerCarton() != null)) {
            return null;
        }
        return lines.stream().filter(l -> l.suggestedSurchargePerCarton() != null)
                .map(l -> l.suggestedSurchargePerCarton().multiply(BigDecimal.valueOf(l.cartons())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** The distance fee shared out by volume over the lines that can be measured, rounded up per carton. */
    static Map<String, BigDecimal> suggestedPerCarton(BigDecimal fee, List<LineBudget> lines) {
        if (fee == null) {
            return Map.of();
        }
        FreightBudgetMath.Result shared = FreightBudgetMath.of(fee, BigDecimal.ZERO, lines.stream()
                .map(l -> new FreightBudgetMath.LineInput(l.sku(), l.cartons(), l.estimable() ? l.cartonVolumeM3()
                        : null)).toList());
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        shared.lines().stream().filter(l -> l.suggestedSurchargePerCarton() != null)
                .forEach(l -> out.put(l.sku(), l.suggestedSurchargePerCarton()));
        return out;
    }

    // ---- what the reader of a quote is shown (pricing plan 2026-12-03 section 2, Q3) ----------------------------

    @Override
    @Transactional(readOnly = true)
    public Optional<Quotes.ShippingFeeDetail> latest(UUID quoteId, SentFreight offer) {
        return estimates.findFirstByQuoteIdAndKindAndMethodInOrderByComputedAtDescIdDesc(quoteId,
                        QuoteShippingEstimateJpaEntity.ON_DEMAND, MATCHABLE)
                .map(row -> feeDetail(row, false, offer));
    }

    /**
     * The newest SENT row kept at or before {@code revision} that keeps the fee - a DISTANCE row, or a BUDGET row sent
     * before 2026-12-05: what that offer went out with.
     */
    @Override
    @Transactional(readOnly = true)
    public Optional<Quotes.ShippingFeeDetail> sent(UUID quoteId, int revision, SentFreight offer) {
        return estimates.findAllByQuoteIdAndKindOrderByComputedAtDescIdDesc(quoteId,
                        QuoteShippingEstimateJpaEntity.SENT).stream()
                .filter(row -> row.getRevision() <= revision)
                .filter(QuoteShippingEstimateService::keepsTheFee)
                .findFirst()
                .map(row -> feeDetail(row, true, offer));
    }

    /**
     * Pricing round 2 item 11: beside each batch's fee by distance, what the offer charges for it - the lines' shipping
     * surcharges times the batch's cartons ({@code chargedFee}) - and the whole fee charged less the fee computed
     * ({@code roundingDifference}): each line's surcharge is the fee shared by volume rounded UP per carton, so the
     * shipping fee charged is at least the fee computed, and the difference is said, not hidden.
     */
    private Quotes.ShippingFeeDetail feeDetail(QuoteShippingEstimateJpaEntity row, boolean sent, SentFreight offer) {
        DistanceFreight freight = distanceFreight(row, lineBudgets(row));
        if (freight == null) {
            return null;
        }
        BigDecimal shippingFee = offer == null || offer.shippingFee() == null ? BigDecimal.ZERO : offer.shippingFee();
        Map<Integer, BigDecimal> charged = chargedPerBatch(offer);
        return new Quotes.ShippingFeeDetail(row.getRevision(), sent, freight.policyId(),
                freight.policyVersionNo(), freight.status(), freight.km(), freight.bandCode(),
                freight.bandChosenByHand(), freight.batches().stream().map(b -> new Quotes.ShippingFeeBatch(
                        b.batchNo(), b.volumeM3(), b.dropFee(), b.volumeFee(), b.extraKmFee(), b.subtotal(),
                        b.minimumApplied(), b.fee(), charged.get(b.batchNo()))).toList(), freight.fee(), shippingFee,
                row.getComputedAt(), freight.unmeasuredSkus(),
                freight.fee() == null ? null : shippingFee.subtract(freight.fee()));
    }

    /**
     * Per batch number, the offer's lines' shipping surcharges times their cartons in it; empty when a line has no
     * surcharge or no split (the fee was typed, not derived from the lines).
     */
    static Map<Integer, BigDecimal> chargedPerBatch(SentFreight offer) {
        Map<Integer, BigDecimal> charged = new LinkedHashMap<>();
        if (offer == null || offer.lines().isEmpty()) {
            return charged;
        }
        for (SentLine line : offer.lines()) {
            if (line.surchargePerCarton() == null || line.batchCartons() == null) {
                return Map.of();
            }
            for (int k = 0; k < line.batchCartons().size(); k++) {
                charged.merge(k + 1, line.surchargePerCarton().multiply(BigDecimal.valueOf(line.batchCartons().get(k))),
                        BigDecimal::add);
            }
        }
        return charged;
    }

    /** A DISTANCE row, or a BUDGET row written before 2026-12-05: its lines, and on a SENT row the fee sent. */
    private static boolean keepsTheFee(QuoteShippingEstimateJpaEntity row) {
        return !QuoteShippingEstimateJpaEntity.VEHICLES.equals(row.getMethod());
    }

    private Snapshot snapshot(QuoteShippingEstimateJpaEntity row, String sentByName) {
        if (keepsTheFee(row)) {
            return new Snapshot(row.getRevision(), row.getPlannedDeliveryBatches(), storedTotals(row), null, null,
                    row.getComputedAt(), sentByName, row.getMethod(), lineBudgets(row),
                    wholeOrNull(row.getShippingFee()), surcharges(row));
        }
        PerBatch perBatch = perBatch(row);
        return new Snapshot(row.getRevision(), row.getPlannedDeliveryBatches(), storedTotals(row),
                options(row.getWholeVehicles()), perBatch == null ? null : perBatch.options(), row.getComputedAt(),
                sentByName, row.getMethod(), null, null, null);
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

    /**
     * The row's lines, each line's suggestion worked out again from the distance fee the row kept (pricing round 2
     * item 4). A BUDGET row written before kept the vehicle budget's figure as the suggestion; read back, it is replaced.
     */
    private List<LineBudget> lineBudgets(QuoteShippingEstimateJpaEntity row) {
        JsonNode node = row.getLineBudgets();
        List<LineBudget> stored = node == null || node.isNull() ? List.of() : json.convertValue(node, LINE_BUDGETS);
        return stored.isEmpty() ? stored : withDistanceSuggestions(stored, wholeOrNull(row.getFreightFee()));
    }

    private List<SentSurcharge> surcharges(QuoteShippingEstimateJpaEntity row) {
        JsonNode node = row.getSurcharges();
        return node == null || node.isNull() ? List.of() : json.convertValue(node, SURCHARGES);
    }

    private static BigDecimal wholeOrNull(BigDecimal amount) {
        return amount == null ? null : amount.setScale(0, java.math.RoundingMode.UNNECESSARY);
    }

    // ---- at send ----------------------------------------------------------------------------------------------------

    /**
     * {@inheritDoc}
     *
     * <p>Looks up the newest ON_DEMAND row of the quote with the offer's v3 fingerprint ({@link #MATCHABLE}), whatever
     * its revision (a revision re-sent with its offer unchanged keeps the estimate Sales made on an earlier one), and
     * appends a SENT DISTANCE row copying it, with the fee sent and each line's surcharge (HOP-DONG-API §1.8). No age
     * limit (O-12). A BUDGET row matched gives its lines as this service reads them - the vehicle budget's figures in
     * its JSON are not copied - and its fee by distance, or nothing when it was estimated before that fee
     * (V20270319000200).</p>
     */
    @Override
    @Transactional
    public void recordAtSend(UUID quoteId, int revision, Integer plannedDeliveryBatches, List<SentLine> lines,
                             UUID sentBy, Instant sentAt, SentFreight freight) {
        QuoteShippingEstimateJpaEntity asked = matching(quoteId, plannedDeliveryBatches, freight);
        List<SentSurcharge> surcharges = freight.lines().stream().map(l -> new SentSurcharge(l.sku(), l.cartons(),
                l.surchargePerCarton(), l.surchargePerCarton() == null ? null
                        : l.surchargePerCarton().multiply(BigDecimal.valueOf(l.cartons())))).toList();
        estimates.saveAndFlush(new QuoteShippingEstimateJpaEntity(Identifiers.newId(), quoteId, revision,
                QuoteShippingEstimateJpaEntity.SENT, asked.getLinesFingerprint(), asked.getPlannedDeliveryBatches(),
                asked.getCartons(), asked.getVolumeM3(), asked.getWeightKg(), asked.getMissing(), null, null, sentBy,
                sentAt).distance(asked.getOriginWarehouseId(), asked.getDeliveryProvinceCode(),
                QuoteShippingEstimateJpaEntity.BUDGET.equals(asked.getMethod())
                        ? json.valueToTree(lineBudgets(asked)) : asked.getLineBudgets(), freight.shippingFee().setScale(0, java.math.RoundingMode.UNNECESSARY),
                json.valueToTree(surcharges)).freight(asked.getFreightPolicyId(), asked.getFreightPolicyVersion(),
                asked.getFreightStatus(), asked.getFreightKm(), asked.getFreightBandCode(), asked.getFreightBatches(),
                asked.getFreightFee()).freightOrigin(asked.getFreightOriginKey()));
    }

    @Override
    @Transactional(readOnly = true)
    public void requireEstimateMatches(UUID quoteId, String quoteNumber, Integer plannedDeliveryBatches,
                                       SentFreight freight) {
        matching(quoteId, plannedDeliveryBatches, freight, quoteNumber);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<LatestEstimate> latestEstimate(UUID quoteId) {
        return estimates.findFirstByQuoteIdAndKindAndMethodInOrderByComputedAtDescIdDesc(quoteId,
                        QuoteShippingEstimateJpaEntity.ON_DEMAND, MATCHABLE)
                .map(row -> new LatestEstimate(row.getId(), row.getLinesFingerprint(),
                        suggestedFeeOf(lineBudgets(row)), row.getComputedAt(), row.getComputedBy()));
    }

    private QuoteShippingEstimateJpaEntity matching(UUID quoteId, Integer plannedDeliveryBatches,
                                                    SentFreight freight) {
        return matching(quoteId, plannedDeliveryBatches, freight, null);
    }

    /**
     * What a send matches: a DISTANCE row, or a BUDGET row estimated before 2026-12-05 for exactly the offer - a quote
     * then waiting for its price approval, which Sales cannot estimate again while it waits, or withdrawn and sent
     * again unchanged, goes out as it would have (owner rule: never block the quote flow; review of PR #647).
     */
    static final List<String> MATCHABLE = List.of(QuoteShippingEstimateJpaEntity.DISTANCE,
            QuoteShippingEstimateJpaEntity.BUDGET);

    /**
     * @throws BusinessException 409 {@code QUOTE_SHIPPING_ESTIMATE_STALE} when no {@link #MATCHABLE} row has the
     *         fingerprint, or it was priced under a policy or from a departure point since replaced
     */
    private QuoteShippingEstimateJpaEntity matching(UUID quoteId, Integer plannedDeliveryBatches, SentFreight freight,
                                                    String quoteNumber) {
        String fingerprint = budgetFingerprint(freight.originWarehouseId(), freight.deliveryAddressKey(),
                plannedDeliveryBatches == null ? 0 : plannedDeliveryBatches, freight.lines());
        String named = quoteNumber == null ? quoteId.toString() : quoteNumber;
        QuoteShippingEstimateJpaEntity found = estimates
                .findFirstByQuoteIdAndKindAndMethodInAndLinesFingerprintOrderByComputedAtDescIdDesc(quoteId,
                        QuoteShippingEstimateJpaEntity.ON_DEMAND, MATCHABLE, fingerprint)
                .orElseThrow(() -> stale(named));
        // Pricing plan section 2: a quote goes out priced under the shipping fee policy of its day. An estimate priced
        // under a version since replaced is estimated again; one from before the policy existed priced nothing by
        // distance and is not held to it.
        if (policyInForce != null && found.getFreightPolicyVersion() != null
                && found.getFreightPolicyVersion() != policyInForce.getAsInt()) {
            throw stale(named);
        }
        // Pricing round 2 item 9: the same for the departure point - an estimate asked from an origin since moved (or
        // set, or never set then) is estimated again. A row from before kept none and is not held to it.
        if (originOf != null && found.getFreightOriginKey() != null
                && !found.getFreightOriginKey().equals(originOf.apply(freight.originWarehouseId()))) {
            throw stale(named);
        }
        return found;
    }

    private static BusinessException stale(String named) {
        return new BusinessException(ErrorCode.QUOTE_SHIPPING_ESTIMATE_STALE, ("Quote %s: no shipping fee was "
                + "estimated for these lines, batches, address and warehouse under the shipping fee policy in force")
                .formatted(named)).localized("refusal.quote.shippingEstimateStale", named);
    }

    /** The version number of the shipping fee policy in force; null in a unit test that wires none. */
    private java.util.function.IntSupplier policyInForce;

    /** The departure point key of a warehouse (item 9); null in a unit test that wires none. */
    private java.util.function.Function<UUID, String> originOf;

    /** The bands of the policy in force (BO note); null in a unit test that wires none. */
    private java.util.function.Supplier<List<com.stockflow.order.internal.domain.FreightDistancePolicy.Band>>
            bandsInForce;

    @org.springframework.beans.factory.annotation.Autowired
    void freightPolicy(FreightDistancePolicyService policies) {
        this.policyInForce = () -> policies.current().versionNo();
        this.bandsInForce = () -> policies.current().policy().bands();
    }

    @org.springframework.beans.factory.annotation.Autowired
    void freightOrigins(FreightDistanceService distances) {
        this.originOf = distances::originKey;
    }


    // ---- the figures ------------------------------------------------------------------------------------------------

    /**
     * The v1 fingerprint of a set of lines and planned batches: the lowercase hex SHA-256 of the batches, then each
     * line as {@code sku|cartons}, sorted by SKU, one per line. Kept for the vehicle rows only; it never matches a send.
     */
    public static String fingerprint(int plannedDeliveryBatches, Collection<Line> lines) {
        StringBuilder text = new StringBuilder().append(plannedDeliveryBatches);
        lines.stream().sorted(Comparator.comparing(Line::sku).thenComparingInt(Line::cartons))
                .forEach(l -> text.append('\n').append(l.sku()).append('|').append(l.cartons()));
        return sha256(text.toString());
    }

    /**
     * The v3 fingerprint of an offer's shipping (HOP-DONG-API §1.8, review fix 2026-12-01): the lowercase hex SHA-256 of
     * <pre>
     * v3
     * &lt;originWarehouseId&gt;
     * &lt;addressKey&gt;                               see {@link #addressKey}
     * &lt;N&gt;
     * &lt;sku&gt;|&lt;cartons&gt;|&lt;c_i1&gt;,&lt;c_i2&gt;,...   one line per carton line, sorted by sku
     * </pre>
     * Validity, terms, prices and surcharges are not in it: they do not change the carriage. A send matches it, so the
     * estimate kept is of exactly the cartons, batches, route and warehouse offered. Rows stored under v2 (the address
     * book entry's id alone) stay readable and simply never match a v3 send. The text names nothing of the vehicle
     * budget, so it kept its version when the budget went: a BUDGET row of exactly the offer still matches.
     *
     * @param addressKey {@link #addressKey}
     */
    public static String budgetFingerprint(UUID originWarehouseId, String addressKey, int plannedDeliveryBatches,
                                           Collection<SentLine> lines) {
        StringBuilder text = new StringBuilder("v3\n").append(originWarehouseId).append('\n').append(addressKey)
                .append('\n').append(plannedDeliveryBatches);
        lines.stream().sorted(Comparator.comparing(SentLine::sku).thenComparingInt(SentLine::cartons))
                .forEach(l -> text.append('\n').append(l.sku()).append('|').append(l.cartons()).append('|')
                        .append(l.batchCartons() == null ? ""
                                : l.batchCartons().stream().map(String::valueOf).collect(Collectors.joining(","))));
        return sha256(text.toString());
    }

    /**
     * The address part of the v3 fingerprint: what the route is priced from, never the address book entry's id. The id
     * survives an edit in place - a customer moving the entry to another street keeps it - so a budget priced for the
     * old route would have matched a send of the new one (review fix 2026-12-01). With an address:
     * {@code addr:<provinceCode>|<wardCode>|<line1>|<line2>|<latitude>|<longitude>}, the lines trimmed, inner spaces
     * collapsed and lower-cased (ROOT), the point at 6 decimals (empty when never placed); without one,
     * {@code province:} and the province (a draft, VC-7).
     */
    public static String addressKey(QuoteDeliveryAddress address, String deliveryProvinceCode) {
        if (address == null) {
            return "province:" + deliveryProvinceCode;
        }
        GeoPoint geo = address.geo();
        return "addr:" + address.provinceCode() + '|' + address.wardCode() + '|' + normalized(address.line1()) + '|'
                + normalized(address.line2()) + '|' + coordinate(geo == null ? null : geo.latitude()) + '|'
                + coordinate(geo == null ? null : geo.longitude());
    }

    private static String normalized(String line) {
        return line == null ? "" : line.strip().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);
    }

    private static String coordinate(BigDecimal value) {
        return value == null ? "" : value.setScale(GeoPoint.SCALE, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    private static List<Line> linesOf(List<Measured> measured) {
        return measured.stream().map(m -> new Line(m.sku(), m.cartons())).toList();
    }

    /** {@link CartonMeasures#measure}: the one measuring the redelivery fee suggestion shares. */
    List<Measured> measure(List<Line> lines) {
        return measures.measure(lines);
    }

    static Totals totalsOf(List<Measured> measured) {
        return CartonMeasures.totalsOf(measured);
    }

    private static BatchTotals batchTotals(List<Measured> batch) {
        Totals t = totalsOf(batch);
        return new BatchTotals(Math.toIntExact(t.cartons()), t.volumeM3(), t.weightKg());
    }

    /** Writes an estimate row in its own short transaction; the caller holds none (it asked the distance before). */
    UUID store(QuoteShippingEstimateJpaEntity row) {
        return writes.execute(s -> estimates.saveAndFlush(row).getId());
    }

    /**
     * The delivery address snapshot the quote holds (VC-7), or null when it holds none: what a saved quote's fee is
     * priced from (review fix 2026-12-01), since the send fingerprints exactly that snapshot.
     */
    QuoteDeliveryAddress savedDelivery(UUID quoteId) {
        return estimates.deliveryOf(quoteId).map(d -> new QuoteDeliveryAddress(d.getAddressId(), d.getRecipientName(),
                d.getPhone(), d.getLine1(), d.getLine2(), d.getWardCode(), d.getWardName(), d.getProvinceCode(),
                d.getProvinceName(), d.getCountryCode(), d.getPostalCode(),
                GeoPoint.ofNullable(d.getLatitude(), d.getLongitude(), d.getGeoSource()))).orElse(null);
    }

    /** A read in its own short read-only transaction. */
    <T> T read(java.util.function.Supplier<T> what) {
        return reads.execute(s -> what.get());
    }

    String displayName(UUID userId) {
        return identities.displayNames(List.of(userId)).get(userId);
    }

    ObjectMapper json() {
        return json;
    }
}
