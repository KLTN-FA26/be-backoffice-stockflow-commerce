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

/**
 * The order module's answer to {@link OrderBatchProgress}: the order and its live contract, its batches (from the
 * delivery schedule once the contract is signed, so state, held cartons, release and delivery read as on every other
 * screen; from the contract's own rows before), its production orders, its open delay alerts, and from payment the
 * installments its goods wait for. Six statements or so, whatever the number of batches - each kind of fact read once
 * for the whole order.
 */
@Service
@Transactional(readOnly = true)
class OrderBatchProgressAdapter implements OrderBatchProgress {

    private static final List<String> ALERT_TYPES = Arrays.stream(DelayAlertType.values()).map(Enum::name).toList();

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
        Contract contract = head.contractId() == null ? null : new Contract(head.contractNumber(),
                head.contractStatus(), head.contractSentAt(), head.contractSignedAt());
        if (head.contractId() == null) {
            return new Progress(orderId, head.orderNumber(), head.customerId(), head.status(), heldFor(head),
                    null, List.of());
        }
        List<OrderBatchProgressQueries.BatchRow> rows = queries.batches(head.contractId());
        if (rows.isEmpty()) {
            return new Progress(orderId, head.orderNumber(), head.customerId(), head.status(), heldFor(head),
                    contract, List.of());
        }
        Map<UUID, DeliveryBatchService.BatchView> scheduled = new HashMap<>();
        if (head.contractSignedAt() != null) {
            DeliveryBatchService.Schedule schedule = schedules.schedules(Set.of(orderId)).get(orderId);
            if (schedule != null) {
                schedule.batches().forEach(b -> scheduled.put(b.batchId(), b));
            }
        }
        List<Due> dues = installments.of(orderId);
        Map<UUID, List<ProductionRow>> production = new HashMap<>();
        queries.production(orderId).forEach(p -> production.computeIfAbsent(p.batchId(), id -> new ArrayList<>())
                .add(p));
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
                    open.getOrDefault(row.batchId(), List.of()).stream().distinct().toList()));
        }
        return new Progress(orderId, head.orderNumber(), head.customerId(), head.status(), heldFor(head), contract,
                batches);
    }

    private static String heldFor(OrderBatchProgressQueries.Head head) {
        return "ON_HOLD".equals(head.status()) ? head.holdReason() : null;
    }

    /**
     * What a batch's goods wait for in money, as {@code PaymentService.dueBeforeHandover} weighs it: the installments on
     * signing, and those before delivery tied to this batch or to none.
     */
    static Payment payment(List<Due> dues, UUID batchId) {
        List<Due> ofBatch = dues.stream().filter(d -> "ON_SIGNING".equals(d.milestone())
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

    /** The batch's production orders summed; a zero count when none was made. */
    static Production production(List<ProductionRow> rows) {
        if (rows.isEmpty()) {
            return new Production(0, 0, null, null, null, null, 0, 0, null, null);
        }
        int drafts = (int) rows.stream().filter(p -> "DRAFT".equals(p.status())
                || "PENDING_APPROVAL".equals(p.status())).count();
        List<ProductionRow> open = rows.stream().filter(p -> p.receivedInFullAt() == null).toList();
        ProductionRow latest = rows.stream().max(Comparator.comparing(ProductionRow::createdAt)).orElseThrow();
        Instant sentAt = rows.stream().map(ProductionRow::sentAt).filter(Objects::nonNull)
                .min(Comparator.naturalOrder()).orElse(null);
        LocalDate needBy = rows.stream().map(ProductionRow::needByDate).filter(Objects::nonNull)
                .min(Comparator.naturalOrder()).orElse(null);
        LocalDate expected = open.stream().map(ProductionRow::expectedCompletionDate).filter(Objects::nonNull)
                .max(Comparator.naturalOrder()).orElse(null);
        Instant firstReceipt = rows.stream().map(ProductionRow::firstReceiptAt).filter(Objects::nonNull)
                .min(Comparator.naturalOrder()).orElse(null);
        Instant receivedInFull = open.isEmpty() ? rows.stream().map(ProductionRow::receivedInFullAt)
                .max(Comparator.naturalOrder()).orElse(null) : null;
        return new Production(rows.size(), drafts, latest.code(), sentAt, needBy, expected,
                rows.stream().mapToInt(ProductionRow::cartons).sum(),
                rows.stream().mapToInt(ProductionRow::receivedCartons).sum(), firstReceipt, receivedInFull);
    }
}
