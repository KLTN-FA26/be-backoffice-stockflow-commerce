package com.stockflow.order.internal.repository;

import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderStatusChange;
import com.stockflow.order.api.OrderSummary;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Read side for list screens. Outside the domain port because paging is Spring Data's vocabulary,
 * which {@code ArchitectureTest} keeps out of {@code internal.domain}.
 */
public interface OrderSearchRepository {

    Page<OrderSummary> findByCustomerId(UUID customerId, Pageable pageable);

    /**
     * @param placedFrom inclusive; null for no lower bound
     * @param placedBefore exclusive; null for no upper bound
     * @param reopenedDrafts audit C1: DRAFT orders whose contract the customer was sent and that is a draft again (its
     *                     revision 2 or later: the customer asked for changes, or a supplement was applied) match too,
     *                     beside {@code statuses} - the customer's list, which never shows a first draft (17 §5.2)
     */
    record Criteria(String search, List<OrderStatus> statuses, UUID customerId,
                    Instant placedFrom, Instant placedBefore, java.util.Set<UUID> warehouseIds,
                    com.stockflow.order.api.CancellationFeeBearer feeBearer, java.util.Set<UUID> customerIds,
                    boolean awaitingShippingWarehouse, boolean reopenedDrafts) {

        /** Without the customer's reopened drafts (audit C1). */
        public Criteria(String search, List<OrderStatus> statuses, UUID customerId, Instant placedFrom,
                        Instant placedBefore, java.util.Set<UUID> warehouseIds,
                        com.stockflow.order.api.CancellationFeeBearer feeBearer, java.util.Set<UUID> customerIds,
                        boolean awaitingShippingWarehouse) {
            this(search, statuses, customerId, placedFrom, placedBefore, warehouseIds, feeBearer, customerIds,
                    awaitingShippingWarehouse, false);
        }

        /** Without the Sales filters (flow audit L4): every customer, any warehouse choice. */
        public Criteria(String search, List<OrderStatus> statuses, UUID customerId, Instant placedFrom,
                        Instant placedBefore, java.util.Set<UUID> warehouseIds,
                        com.stockflow.order.api.CancellationFeeBearer feeBearer) {
            this(search, statuses, customerId, placedFrom, placedBefore, warehouseIds, feeBearer, null, false);
        }

        /** No fee-bearer filter. */
        public Criteria(String search, List<OrderStatus> statuses, UUID customerId, Instant placedFrom,
                        Instant placedBefore, java.util.Set<UUID> warehouseIds) {
            this(search, statuses, customerId, placedFrom, placedBefore, warehouseIds, null);
        }

        /** No warehouse limit. */
        public Criteria(String search, List<OrderStatus> statuses, UUID customerId, Instant placedFrom,
                        Instant placedBefore) {
            this(search, statuses, customerId, placedFrom, placedBefore, null, null);
        }
    }

    /**
     * Whether the order ships from, or was released to, one of {@code warehouseIds} (team plan 5-7 review M1): what a
     * caller limited to warehouses may read of it. False for an unknown order and for an empty set.
     */
    boolean inWarehouses(UUID orderId, java.util.Set<UUID> warehouseIds);

    /** Rows carry the contact block and shipping address — the list shows the recipient — but no lines. */
    Page<OrderSummary> search(Criteria criteria, Pageable pageable);

    List<OrderStatusChange> history(UUID orderId);

    /**
     * READY_TO_FULFILL orders of {@code warehouseId} (any when null) within the caller's warehouse scope, with no task
     * yet, the PARTIALLY_FULFILLED ones among {@code awaitingBatchOrders} (07 BR-07: their latest released batch
     * has none), and the orders awaiting stock among {@code prePickable} (07 §4.1 step 1), each with its lines; the
     * customer's name is left for the service to resolve.
     */
    Page<com.stockflow.order.api.FulfillmentCandidate> awaitingTask(UUID warehouseId,
                                                                    Collection<UUID> awaitingBatchOrders,
                                                                    Collection<UUID> prePickable,
                                                                    Pageable pageable);

    /**
     * AWAITING_STOCK orders shipping from {@code warehouseId} (any when null), within the caller's warehouse scope by
     * their shipping warehouse, not released and with no task: those whose part held may be picked before their
     * release (07 §4.1 step 1). Whether anything is held for them is the service's to ask.
     */
    List<UUID> awaitingStockWithoutTask(UUID warehouseId);

    /**
     * How many lines each of these orders has, in one query. An order with no lines is absent from the
     * map; empty input gives an empty map without touching the database.
     */
    Map<UUID, Integer> lineCounts(Collection<UUID> orderIds);

    /**
     * The SKU of each order's first line - the line with the lowest id, the first written, as the order's lines are
     * listed - in one query. An order with no lines is absent; empty input gives an empty map without touching the
     * database.
     */
    Map<UUID, String> firstLineSkus(Collection<UUID> orderIds);

    /**
     * Which of these orders have a shipment handed over (any outcome since), in one query: a list row carries no
     * shipments, and a PARTIALLY_FULFILLED order may have none yet (WF4-PF-STATUS, 2026-11-12). Empty input gives an
     * empty set without touching the database.
     */
    java.util.Set<UUID> withShipments(Collection<UUID> orderIds);

    /**
     * Which of these orders had a fee kept with their cancellation or a closure of the rest that the company bears
     * (D50), in one query. Empty input gives an empty set without touching the database.
     */
    java.util.Set<UUID> withFeeBorneByCompany(Collection<UUID> orderIds);
}
