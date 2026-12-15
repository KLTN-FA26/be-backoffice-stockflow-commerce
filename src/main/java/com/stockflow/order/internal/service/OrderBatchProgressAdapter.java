package com.stockflow.order.internal.service;

import com.stockflow.order.api.OrderBatchProgress;
import com.stockflow.order.internal.domain.DelayAlertType;
import com.stockflow.order.internal.repository.OrderBatchProgressQueries;
import com.stockflow.order.internal.repository.OrderBatchProgressQueries.ProductionRow;
import com.stockflow.order.internal.repository.OrderSearchRepository;
import com.stockflow.order.internal.repository.ProductionProgressQueries;
import com.stockflow.payment.api.InstallmentsBeforeDelivery;
import com.stockflow.payment.api.InstallmentsBeforeDelivery.Due;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The order module's answer to {@link OrderBatchProgress}: the order, its hold and its live contract, its batches (from
 * the delivery schedule once the contract is signed, so state, held cartons, release and delivery read as on every
 * other screen; from the contract's own rows before), its production orders, its open delay alerts, what is still open
 * after its deliveries, and from payment the installments its goods wait for. A fixed number of statements whatever
 * the number of batches - each kind of fact read once for the whole order.
 */
@Service
@Transactional(readOnly = true)
class OrderBatchProgressAdapter implements OrderBatchProgress {

    private static final List<String> ALERT_TYPES = Arrays.stream(DelayAlertType.values()).map(Enum::name).toList();
    private static final Set<String> DRAFT_STATUSES = Set.of("DRAFT", "PENDING_APPROVAL");
    private static final Set<String> FINISHED_STATUSES = Set.of("RECEIVED", "CLOSED");
    /** A draft order has no installment yet. */
    private static final Payment NOTHING_TO_PAY = new Payment(0, 0, false, null, null);

    private final OrderBatchProgressQueries queries;
    private final OrderSearchRepository search;
    private final DeliveryBatchService schedules;
    private final ProductionProgressQueries alerts;
    private final InstallmentsBeforeDelivery installments;

    OrderBatchProgressAdapter(OrderBatchProgressQueries queries, OrderSearchRepository search,
                              DeliveryBatchService schedules, ProductionProgressQueries alerts,
                              InstallmentsBeforeDelivery installments) {
        this.queries = queries;
        this.search = search;
        this.schedules = schedules;
        this.alerts = alerts;
        this.installments = installments;
    }

    @Override
    public Optional<Progress> of(UUID orderId, Set<UUID> warehouseLimit) {
        if (orderId == null) {
            return Optional.empty();
        }
        // A caller limited to warehouses reads an order of theirs only, judged as the order's own screens judge it.
        if (warehouseLimit != null && !search.inWarehouses(orderId, warehouseLimit)) {
            return Optional.empty();
        }
        return queries.head(orderId).map(head -> progress(orderId, head));
    }

    private Progress progress(UUID orderId, OrderBatchProgressQueries.Head head) {
        if (head.contractId() == null) {
            // A draft order: nothing but the contract to draw up - one batch standing for the whole order.
            return progress(orderId, head, null, List.of(wholeOrder(NOTHING_TO_PAY, Production.none(), List.of())));
        }
        Contract contract = new Contract(head.contractNumber(), head.contractStatus(), head.contractSentAt(),
                head.customerSignedAt(), head.contractSignedAt(), head.creditReviewSince(), head.termsReviewSince());
        List<OrderBatchProgressQueries.BatchRow> rows = queries.batches(head.contractId());
        List<Due> dues = installments.of(orderId);
        Map<UUID, List<ProductionRow>> production = byBatch(queries.production(orderId), ProductionRow::batchId);
        Map<UUID, List<FollowUp>> followUps = new HashMap<>();
        queries.followUps(orderId).forEach(f -> followUps.computeIfAbsent(f.batchId(), id -> new ArrayList<>())
                .add(new FollowUp(f.kind(), f.stage(), f.since())));
        if (rows.isEmpty()) {
            // An order of before the delivery schedule: it goes out whole.
            return progress(orderId, head, contract, List.of(wholeOrder(payment(dues, null),
                    production(production.getOrDefault(null, List.of())), followUps.getOrDefault(null, List.of()))));
        }
        Map<UUID, DeliveryBatchService.BatchView> scheduled = new HashMap<>();
        if (head.contractSignedAt() != null) {
            DeliveryBatchService.Schedule schedule = schedules.schedules(Set.of(orderId)).get(orderId);
            if (schedule != null) {
                schedule.batches().forEach(b -> scheduled.put(b.batchId(), b));
            }
        }
        Map<UUID, List<String>> open = new HashMap<>();
        alerts.openAlertsOf(rows.stream().map(OrderBatchProgressQueries.BatchRow::batchId).toList(), ALERT_TYPES)
                .forEach(a -> open.computeIfAbsent(a.batchId(), id -> new ArrayList<>()).add(a.type()));
        List<Batch> batches = new ArrayList<>();
        for (OrderBatchProgressQueries.BatchRow row : rows) {
            DeliveryBatchService.BatchView view = scheduled.get(row.batchId());
            int held = view == null ? 0 : view.lines().stream().mapToInt(DeliveryBatchService.BatchLine::heldCartons)
                    .sum();
            batches.add(new Batch(row.batchId(), row.seq(),
                    view == null ? row.windowStart() : view.windowStart(),
                    view == null ? row.windowEnd() : view.windowEnd(),
                    view == null ? null : view.state().name(), view != null && view.late(), row.cartons(), held,
                    view == null ? null : view.releasedAt(), view == null ? null : view.deliveredAt(),
                    payment(dues, row.batchId()), production(production.getOrDefault(row.batchId(), List.of())),
                    open.getOrDefault(row.batchId(), List.of()).stream().distinct().toList(),
                    followUps.getOrDefault(row.batchId(), List.of())));
        }
        return progress(orderId, head, contract, batches);
    }

    private static Progress progress(UUID orderId, OrderBatchProgressQueries.Head head, Contract contract,
                                     List<Batch> batches) {
        boolean held = "ON_HOLD".equals(head.status());
        return new Progress(orderId, head.orderNumber(), head.customerId(), head.status(),
                held ? head.holdReason() : null, held ? head.holdSince() : null,
                contract != null && productionAllowed(head.status()), head.shippingWarehouseId() != null, contract,
                batches);
    }

    /** As {@code ProductionOrderService} allows a production order to be drawn up: one rule, read from there. */
    static boolean productionAllowed(String orderStatus) {
        return ProductionOrderService.PRODUCIBLE.stream().anyMatch(s -> s.name().equals(orderStatus));
    }

    /** The batch standing for a whole order without a delivery schedule. */
    private static Batch wholeOrder(Payment payment, Production production, List<FollowUp> followUps) {
        return new Batch(null, 0, null, null, null, false, 0, 0, null, null, payment, production, List.of(),
                followUps);
    }

    private static <T> Map<UUID, List<T>> byBatch(List<T> rows, Function<T, UUID> batch) {
        Map<UUID, List<T>> by = new HashMap<>();
        rows.forEach(r -> by.computeIfAbsent(batch.apply(r), id -> new ArrayList<>()).add(r));
        return by;
    }

    /**
     * What a batch's goods wait for in money, as {@code PaymentService.dueBeforeHandover} weighs it: the installments on
     * signing, and those before delivery tied to this batch or to none; for a whole order ({@code batchId} null) every
     * one before delivery.
     */
    static Payment payment(List<Due> dues, UUID batchId) {
        List<Due> ofBatch = dues.stream().filter(d -> batchId == null || "ON_SIGNING".equals(d.milestone())
                || d.deliveryBatchId() == null || d.deliveryBatchId().equals(batchId)).toList();
        int paid = (int) ofBatch.stream().filter(Due::paid).count();
        List<Due> unpaid = ofBatch.stream().filter(d -> !d.paid()).toList();
        boolean anyDue = unpaid.stream().anyMatch(d -> !"NOT_DUE".equals(d.status()));
        LocalDate nextDue = unpaid.stream().map(Due::dueDate).filter(Objects::nonNull).min(Comparator.naturalOrder())
                .orElse(null);
        Instant paidInFull = !ofBatch.isEmpty() && unpaid.isEmpty() ? ofBatch.stream().map(Due::paidAt)
                .filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null) : null;
        return new Payment(ofBatch.size(), paid, anyDue, nextDue, paidInFull);
    }

    /**
     * The batch's production orders counted by where each stands (SOAT-CODE-4 #2, #3): a draft is the coordinator's,
     * one sent with no goods at the dock is its producer's - also one received in part, which still owes the rest -,
     * one with a receipt being counted is the warehouse's, one received in full or closed is finished. Never a minimum
     * over all of them: one order received says nothing of another still at its producer.
     */
    static Production production(List<ProductionRow> rows) {
        if (rows.isEmpty()) {
            return Production.none();
        }
        Predicate<ProductionRow> draft = p -> DRAFT_STATUSES.contains(p.status());
        Predicate<ProductionRow> finished = p -> FINISHED_STATUSES.contains(p.status());
        Predicate<ProductionRow> atDock = p -> !draft.test(p) && !finished.test(p) && p.openReceiptAt() != null;
        Predicate<ProductionRow> atProducer = p -> !draft.test(p) && !finished.test(p) && p.openReceiptAt() == null;
        List<ProductionRow> producing = rows.stream().filter(atProducer).toList();
        int drafts = count(rows, draft);
        int finishedCount = count(rows, finished);
        ProductionRow latest = rows.stream().max(Comparator.comparing(ProductionRow::createdAt)).orElseThrow();
        Instant sentAt = earliest((producing.isEmpty() ? rows : producing).stream().map(ProductionRow::sentAt).toList());
        LocalDate needBy = rows.stream().map(ProductionRow::needByDate).filter(Objects::nonNull)
                .min(Comparator.naturalOrder()).orElse(null);
        LocalDate expected = producing.stream().map(ProductionRow::expectedCompletionDate).filter(Objects::nonNull)
                .max(Comparator.naturalOrder()).orElse(null);
        Instant arrivedAt = drafts == 0 && producing.isEmpty() ? latest(rows.stream()
                .map(p -> p.lastReceiptAt() != null ? p.lastReceiptAt() : p.finishedAt()).toList()) : null;
        Instant dockSince = earliest(rows.stream().filter(atDock).map(ProductionRow::openReceiptAt).toList());
        Instant receivedInFull = finishedCount == rows.size() ? latest(rows.stream().map(ProductionRow::finishedAt)
                .toList()) : null;
        int closedShort = count(rows, p -> "CLOSED".equals(p.status()) && p.receivedCartons() < p.cartons());
        return new Production(rows.size(), drafts, producing.size(), count(rows, atDock), finishedCount, closedShort,
                latest.code(), sentAt, needBy, expected, rows.stream().mapToInt(ProductionRow::cartons).sum(),
                rows.stream().mapToInt(ProductionRow::receivedCartons).sum(), arrivedAt, dockSince, receivedInFull);
    }

    private static int count(List<ProductionRow> rows, Predicate<ProductionRow> test) {
        return (int) rows.stream().filter(test).count();
    }

    private static Instant earliest(List<Instant> moments) {
        return moments.stream().filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null);
    }

    private static Instant latest(List<Instant> moments) {
        return moments.stream().filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
    }
}
