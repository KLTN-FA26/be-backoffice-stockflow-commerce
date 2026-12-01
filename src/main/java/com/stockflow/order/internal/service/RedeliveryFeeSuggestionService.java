package com.stockflow.order.internal.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.DeliveryFailureCase;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.RedeliveryMode;
import com.stockflow.order.internal.entity.DeliveryFailureFeeSuggestionJpaEntity;
import com.stockflow.order.internal.repository.DeliveryFailureFeeSuggestionJpaRepository;
import com.stockflow.order.internal.service.CartonMeasures.Measured;
import com.stockflow.order.spi.QuoteShippingEstimator.VehicleOption;
import com.stockflow.product.api.CustomerSkus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The redelivery fee suggestion (WF-05 redelivery spec §3.9, r2; kltn-docs 17 §4.15 step 64a, 15 §4.10 step 29, D58
 * (4)): a figure the system offers Sales before they enter the fee of a decision to deliver again - stored, so the case
 * keeps "suggested X, charged Y" (both figures, D58), and never copied into the fee: Sales type it.
 *
 * <pre>
 *   read-only transaction: the case OPEN and owed, the batch WITH_NEXT_BATCH rides with, the cartons measured
 *   no transaction:        the sources asked in turn ({@link RedeliveryFeeSource}) - the planner runs for seconds
 *   write transaction:     the append-only suggestion row
 * </pre>
 *
 * <p>Nothing is locked while the planner runs; the decision checks everything again under the order's lock, and checks
 * that a suggestion it names is this case's, of the same mode and batch. A suggestion is not required to decide (A15):
 * a missing vehicle price or an estimator timeout never blocks Sales.</p>
 *
 * <p><b>The cartons.</b> Returned: each line of the case, its units in whole cartons of its {@code unitsPerCarton}
 * (whole by {@code DeliveryFailureCase.requireWholeCartons}) - every carton of the shipment, opened ones included, since
 * the redelivery carries the units whatever stock covers them. The next batch: its {@code delivery_batch_line.cartons}.
 * Both measured by {@link CartonMeasures}, as the quote estimate measures; a SKU that cannot be measured is named in
 * {@code missing} and left out.</p>
 */
@Service
public class RedeliveryFeeSuggestionService {

    /** Why a suggestion has no amount, besides the sources' own reasons: none of the returned cartons can be measured. */
    static final String NOTHING_ESTIMABLE = "NOTHING_ESTIMABLE";

    /** The cartons an estimate was asked for, and what came back. */
    public record Estimate(long cartons, BigDecimal volumeM3, BigDecimal weightKg, List<VehicleOption> options) {
    }

    /**
     * A suggestion as Sales see it.
     *
     * @param amount            whole VND before VAT; null when not priced ({@code notPricedBecause} says why)
     * @param withReturnedGoods the trip with the returned goods (with the next batch's too, for WITH_NEXT_BATCH)
     * @param nextBatchAlone    the next batch's own trip, WITH_NEXT_BATCH only
     * @param missing           the SKUs whose carton could not be measured, as the quote estimate names them
     */
    public record Suggestion(UUID suggestionId, UUID caseId, RedeliveryMode mode, UUID travelsWithBatchId,
                             Integer travelsWithBatchSeq, BigDecimal amount, String currency, String source,
                             String notPricedBecause, Estimate withReturnedGoods, Estimate nextBatchAlone,
                             List<QuoteShippingEstimateService.Missing> missing, Instant computedAt,
                             String computedByName) {
    }

    /** What the row's {@code basis} keeps, so the figures stay answerable after vehicle prices change. */
    record Basis(Integer travelsWithBatchSeq, Estimate withReturnedGoods, Estimate nextBatchAlone,
                 List<QuoteShippingEstimateService.Missing> missing) {
    }

    /** What the read-only step hands the sources: the question, the figures shown beside it, the missing SKUs. */
    private record Prepared(RedeliveryFeeSource.FeeQuestion question, Integer travelsWithBatchSeq,
                            QuoteShippingEstimateService.Totals returnedTotals,
                            QuoteShippingEstimateService.Totals nextBatchTotals,
                            List<QuoteShippingEstimateService.Missing> missing) {
    }

    private final OrderRepository orders;
    private final DeliveryFailureCases cases;
    private final DeliveryBatchService batches;
    private final CartonMeasures measures;
    private final List<RedeliveryFeeSource> sources;
    private final DeliveryFailureFeeSuggestionJpaRepository suggestions;
    private final IdentityService identities;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate reads;
    private final TransactionTemplate writes;

    RedeliveryFeeSuggestionService(OrderRepository orders, DeliveryFailureCases cases, DeliveryBatchService batches,
                                   UomConversionService units, CustomerSkus customerSkus,
                                   List<RedeliveryFeeSource> sources,
                                   DeliveryFailureFeeSuggestionJpaRepository suggestions, IdentityService identities,
                                   ObjectMapper json, Clock clock, PlatformTransactionManager transactionManager) {
        this.orders = orders;
        this.cases = cases;
        this.batches = batches;
        this.measures = new CartonMeasures(units, customerSkus);
        this.sources = List.copyOf(sources);
        this.suggestions = suggestions;
        this.identities = identities;
        this.json = json;
        this.clock = clock;
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
        this.writes = new TransactionTemplate(transactionManager);
    }

    /**
     * Suggests a fee for delivering again the goods of case {@code caseId} of order {@code orderId}, and stores it.
     *
     * @throws BusinessException {@code DELIVERY_FAILURE_CASE_NOT_FOUND}; {@code DELIVERY_FAILURE_INVALID_TRANSITION}
     *         (the case does not wait for a decision); {@code DELIVERY_FAILURE_NO_NEXT_BATCH};
     *         {@code DELIVERY_BATCH_NOT_NEXT}; {@code VALIDATION_FAILED} (no mode); and the estimator's own
     *         {@code QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE}, {@code QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS}
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Suggestion suggest(CurrentUser user, UUID orderId, UUID caseId, RedeliveryMode mode,
                              UUID travelsWithBatchId) {
        if (mode == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Say how the goods are delivered again");
        }
        Prepared prepared = reads.execute(s -> prepare(orderId, caseId, mode, travelsWithBatchId));
        RedeliveryFeeSource.SourcedFee fee;
        if (prepared.question().returned().isEmpty()) {
            // No returned carton can be measured: nothing to plan, and the suggestion says why.
            fee = new RedeliveryFeeSource.SourcedFee(null, null, VehicleRentalFeeSource.SOURCE, NOTHING_ESTIMABLE,
                    List.of(), List.of());
        } else {
            fee = ask(prepared.question());
        }
        Estimate withReturned = estimate(mode == RedeliveryMode.WITH_NEXT_BATCH
                ? sum(prepared.returnedTotals(), prepared.nextBatchTotals()) : prepared.returnedTotals(),
                fee.withReturnedGoods());
        Estimate alone = mode == RedeliveryMode.WITH_NEXT_BATCH
                ? estimate(prepared.nextBatchTotals(), fee.nextBatchAlone()) : null;
        Basis basis = new Basis(prepared.travelsWithBatchSeq(), withReturned, alone, prepared.missing());
        Instant now = clock.instant();
        DeliveryFailureFeeSuggestionJpaEntity row = new DeliveryFailureFeeSuggestionJpaEntity(Identifiers.newId(),
                caseId, mode.name(), prepared.question().mode() == RedeliveryMode.WITH_NEXT_BATCH ? travelsWithBatchId
                : null, fee.amount(), fee.currency(), fee.source(), fee.notPricedBecause(), json.valueToTree(basis),
                user.userId(), now);
        writes.executeWithoutResult(s -> suggestions.saveAndFlush(row));
        return toSuggestion(row, identities.displayNames(List.of(user.userId())).get(user.userId()));
    }

    /** The case's suggestions, newest first, for the history beside the decision. */
    @Transactional(readOnly = true)
    public List<Suggestion> ofCase(UUID orderId, UUID caseId) {
        return ofCase(orderId, caseId, null);
    }

    /**
     * The same, for a caller limited to {@code warehouses} (review A3): only a case whose goods came back to one of them,
     * the rule the case list reads by - another answers 404 as an unknown case does. Null: no limit.
     */
    @Transactional(readOnly = true)
    public List<Suggestion> ofCase(UUID orderId, UUID caseId, Set<UUID> warehouses) {
        DeliveryFailureCase failure = load(orderId, caseId);
        if (warehouses != null && !warehouses.contains(failure.warehouseId())) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_CASE_NOT_FOUND, "No delivery failure case " + caseId
                    + " on order " + orderId);
        }
        List<DeliveryFailureFeeSuggestionJpaEntity> rows = suggestions.findAllByCaseIdOrderByComputedAtDescIdDesc(
                caseId);
        Set<UUID> people = new LinkedHashSet<>();
        rows.forEach(row -> people.add(row.getComputedBy()));
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identities.displayNames(people);
        return rows.stream().map(row -> toSuggestion(row, names.get(row.getComputedBy()))).toList();
    }

    /**
     * The first source's answer that prices the trip; failing that, the first answer at all - a suggestion that says
     * why nothing was priced is still worth storing and showing (A15).
     */
    private RedeliveryFeeSource.SourcedFee ask(RedeliveryFeeSource.FeeQuestion question) {
        RedeliveryFeeSource.SourcedFee first = null;
        for (RedeliveryFeeSource source : sources) {
            Optional<RedeliveryFeeSource.SourcedFee> answer = source.price(question);
            if (answer.isPresent() && answer.get().priced()) {
                return answer.get();
            }
            if (first == null && answer.isPresent()) {
                first = answer.get();
            }
        }
        if (first == null) {
            throw new IllegalStateException("No redelivery fee source answered");
        }
        return first;
    }

    private Prepared prepare(UUID orderId, UUID caseId, RedeliveryMode mode, UUID travelsWithBatchId) {
        DeliveryFailureCase failure = load(orderId, caseId);
        Order order = orders.findById(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
        if (failure.status() == DeliveryFailureCase.Status.OPEN && failure.awaitingReceipt()) {
            // Priced on what came back: refused, not guessed, while the goods are on their way (PR 1's report-time
            // case) - the decision it would inform waits for the receipt too.
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_GOODS_NOT_RECEIVED, ("Order %s: the goods of the "
                    + "shipment are still on their way back; a redelivery fee is suggested once they are received")
                    .formatted(order.orderNumber()));
        }
        if (failure.status() != DeliveryFailureCase.Status.OPEN || !order.owesUnitsOf(failure.shipmentId())) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Delivery failure case of "
                    + "receipt %s does not wait for a decision; there is no redelivery fee to suggest")
                    .formatted(failure.receiptNumber()));
        }
        Map<UUID, OrderLine> lines = new LinkedHashMap<>();
        order.lines().forEach(line -> lines.put(line.id(), line));
        List<QuoteShippingEstimateService.Line> returned = new ArrayList<>();
        failure.units().forEach((lineId, units) -> {
            OrderLine line = lines.get(lineId);
            if (line != null) {
                int perCarton = line.unitsPerCarton() == null || line.unitsPerCarton() < 1 ? 1 : line.unitsPerCarton();
                returned.add(new QuoteShippingEstimateService.Line(line.sku().code(), units / perCarton));
            }
        });
        DeliveryBatch next = null;
        if (mode == RedeliveryMode.WITH_NEXT_BATCH) {
            // Review M1 / S2 (owner decision 2): only what the decision would accept is priced.
            next = batches.rideableAfter(order, failure.deliveryBatchId(), failure.warehouseId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.DELIVERY_FAILURE_NO_NEXT_BATCH, ("Order %s has "
                            + "no delivery batch the goods of receipt %s can ride with now; price a trip of their own")
                            .formatted(order.orderNumber(), failure.receiptNumber())));
            if (!next.id().equals(travelsWithBatchId)) {
                throw new BusinessException(ErrorCode.DELIVERY_BATCH_NOT_NEXT, ("Order %s: the goods of receipt %s ride "
                        + "with delivery batch %d, the next not released").formatted(order.orderNumber(),
                        failure.receiptNumber(), next.seq()));
            }
        }
        List<QuoteShippingEstimateService.Line> batchLines = new ArrayList<>();
        if (next != null) {
            next.lines().forEach(l -> {
                OrderLine line = lines.get(l.orderLineId());
                if (line != null && l.cartons() > 0) {
                    batchLines.add(new QuoteShippingEstimateService.Line(line.sku().code(), l.cartons()));
                }
            });
        }
        List<Measured> returnedMeasured = merged(measures.measure(returned));
        List<Measured> batchMeasured = merged(measures.measure(batchLines));
        List<QuoteShippingEstimateService.Missing> missing = new ArrayList<>();
        Set<String> named = new LinkedHashSet<>();
        for (Measured m : concat(returnedMeasured, batchMeasured)) {
            if (m.missing() != null && named.add(m.sku())) {
                missing.add(new QuoteShippingEstimateService.Missing(m.sku(), m.missing()));
            }
        }
        RedeliveryFeeSource.FeeQuestion question = new RedeliveryFeeSource.FeeQuestion(orderId, caseId, mode,
                failure.warehouseId(), CartonMeasures.cartons(estimable(returnedMeasured)),
                next == null ? null : CartonMeasures.cartons(estimable(batchMeasured)));
        return new Prepared(question, next == null ? null : next.seq(),
                CartonMeasures.totalsOf(estimable(returnedMeasured)),
                next == null ? null : CartonMeasures.totalsOf(estimable(batchMeasured)), List.copyOf(missing));
    }

    /** One entry per SKU: a case or a batch may carry two lines of one SKU, and the planner wants each ref once. */
    private static List<Measured> merged(List<Measured> measured) {
        Map<String, Measured> bySku = new LinkedHashMap<>();
        for (Measured m : measured) {
            bySku.merge(m.sku(), m, (a, b) -> new Measured(a.sku(), a.cartons() + b.cartons(), a.carton(),
                    a.missing()));
        }
        return List.copyOf(bySku.values());
    }

    private static List<Measured> estimable(List<Measured> measured) {
        return measured.stream().filter(m -> m.missing() == null && m.cartons() > 0).toList();
    }

    private static List<Measured> concat(List<Measured> a, List<Measured> b) {
        List<Measured> all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }

    private static Estimate estimate(QuoteShippingEstimateService.Totals totals, List<VehicleOption> options) {
        return new Estimate(totals.cartons(), totals.volumeM3(), totals.weightKg(), options);
    }

    private static QuoteShippingEstimateService.Totals sum(QuoteShippingEstimateService.Totals a,
                                                           QuoteShippingEstimateService.Totals b) {
        if (b == null) {
            return a;
        }
        return new QuoteShippingEstimateService.Totals(a.cartons() + b.cartons(), a.volumeM3().add(b.volumeM3()),
                a.weightKg().add(b.weightKg()), List.of(), List.of());
    }

    private DeliveryFailureCase load(UUID orderId, UUID caseId) {
        return cases.find(caseId).filter(failure -> failure.orderId().equals(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.DELIVERY_FAILURE_CASE_NOT_FOUND,
                        "No delivery failure case " + caseId + " on order " + orderId));
    }

    private Suggestion toSuggestion(DeliveryFailureFeeSuggestionJpaEntity row, String computedByName) {
        JsonNode node = row.getBasis();
        Basis basis = node == null || node.isNull() ? new Basis(null, null, null, List.of())
                : json.convertValue(node, Basis.class);
        return new Suggestion(row.getId(), row.getCaseId(), RedeliveryMode.valueOf(row.getMode()),
                row.getTravelsWithBatchId(), basis.travelsWithBatchSeq(), row.getAmount(), row.getCurrency(),
                row.getSource(), row.getNotPricedBecause(), basis.withReturnedGoods(), basis.nextBatchAlone(),
                basis.missing() == null ? List.of() : basis.missing(), row.getComputedAt(), computedByName);
    }
}
