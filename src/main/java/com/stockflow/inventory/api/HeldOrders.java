package com.stockflow.inventory.api;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * The orders that cartons waiting in a dispatch area came back for, as the warehouse needs to see them when it plans a
 * putaway trip (WF-05 redelivery, team decision 2026-12-02): an order whose delivery failed is ON_HOLD until Sales
 * decide, and the cartons a carrier brought back for it may be put away from the dispatch area they returned to.
 *
 * <p>An interface in {@code inventory :: api} implemented <b>by the order module</b>, as {@link ReturnedShipmentCases}:
 * {@code order} already depends on {@code inventory :: api}, so inventory calling the order module would close a cycle.
 * Optional to inventory: a context without the order module answers no orders.</p>
 */
public interface HeldOrders {

    /** By order id, those of {@code orderIds} that exist, with their status now. */
    Map<UUID, HeldOrder> ordersOf(Collection<UUID> orderIds);

    /**
     * An order as the warehouse names it.
     *
     * @param status     its status ({@code ON_HOLD}, …)
     * @param holdReason why it is held ({@code DELIVERY_FAILED}, …); null when it is not
     */
    record HeldOrder(UUID orderId, String orderNumber, String status, String holdReason) {
    }
}
