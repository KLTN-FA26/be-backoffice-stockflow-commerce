package com.stockflow.order.internal.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Read port of the production schedule and the delay flags (4A-7, kltn-docs 17 §4.12): one statement per kind of
 * fact, all inside the {@code ordering} schema - warehouse codes and customer names are the caller's to look up.
 */
public interface ProductionScheduleQuery {

    /** An open production order as the schedule shows it (step 47). */
    record ScheduledProduction(UUID productionOrderId, String code, ProductionOrderStatus status,
                               UUID salesOrderId, String orderNumber,
                               UUID customerId, UUID deliveryBatchId, int batchSeq, LocalDate windowStart,
                               LocalDate windowEnd, UUID receivingWarehouseId, LocalDate needByDate,
                               LocalDate expectedCompletionDate, int cartons, int receivedCartons,
                               boolean sampleApprovalRequired, ProductionOrderKind kind,
                               UUID workshopId, String workshopCode, String workshopName) {
    }

    /** A sales order whose batches the schedule or the sweep looks at. */
    record FollowedOrder(UUID salesOrderId, String orderNumber, UUID customerId, UUID shippingWarehouseId,
                         String status) {
    }

    /** An alert with what names its subject, for the order page and the alert list. */
    record AlertView(UUID id, DelayAlertType type, UUID salesOrderId, String orderNumber, UUID productionOrderId,
                     String productionOrderCode, UUID deliveryBatchId, Integer batchSeq, UUID warehouseId,
                     Instant openedAt, Instant closedAt) {
    }

    /**
     * The production orders still open (DRAFT to PARTIALLY_RECEIVED), the one changed last first (SORT-COL-0303), at most {@code limit}.
     * Every filter null means "any"; {@code from} / {@code to} bound the need-by day, both included; {@code warehouses}
     * not null: only those received at one of them (a warehouse-bound caller's); {@code alertsOnly}: only those with an
     * open alert of their own or a DELIVERY_LATE on their batch.
     */
    List<ScheduledProduction> openProductionOrders(UUID warehouseId, UUID workshopId, LocalDate from, LocalDate to,
                                                   Collection<UUID> warehouses, boolean alertsOnly, int limit);

    /**
     * The production orders carrying an open alert of their own, or still open (DRAFT to PARTIALLY_RECEIVED) with a
     * DELIVERY_LATE on their batch - the rule of {@link #openProductionOrders}' {@code alertsOnly}, for the production
     * order list's: a batch late with its goods already in leaves production nothing to do. Few: an alert is open
     * only while its condition holds.
     */
    java.util.Set<UUID> productionOrdersWithOpenAlerts();

    /** The expected completion day of each production order of the sales order that has one (17 §4.3 step 8). */
    Map<UUID, LocalDate> expectedCompletionDates(UUID salesOrderId);

    /**
     * The orders in one of {@code statuses} with a signed contract that may have a batch to show, the one changed last first
     * (SORT-COL-0303), at most {@code limit}: a batch whose window starts within {@code from} / {@code to} (both
     * included, null for open-ended; a batch with no window passes only when neither is given) and, with
     * {@code alertsOnly}, that carries an open alert. {@code warehouseId} and {@code warehouses} as for
     * {@link #openProductionOrders}, on the order's shipping warehouse (an order with none passes neither). A candidate
     * set - whether a batch is short is counted afterwards - narrowed in SQL so that count runs for few orders.
     */
    List<FollowedOrder> ordersIn(Collection<String> statuses, UUID warehouseId, Collection<UUID> warehouses,
                                 LocalDate from, LocalDate to, boolean alertsOnly, int limit);

    /** One page of alerts and how many there are in all. */
    record AlertPage(List<AlertView> items, long total) {
    }

    /**
     * Alerts, newest first: of one sales order when given, of one of {@code types} only (an empty set finds nothing),
     * open ones only when {@code openOnly}; with {@code warehouses} not null, only those whose warehouse - read where it
     * lives now - is one of them.
     */
    AlertPage alerts(UUID salesOrderId, Collection<DelayAlertType> types, boolean openOnly, Collection<UUID> warehouses,
                     int limit, long offset);
}
