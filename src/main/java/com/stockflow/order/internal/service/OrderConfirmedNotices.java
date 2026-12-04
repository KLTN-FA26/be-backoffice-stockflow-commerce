package com.stockflow.order.internal.service;

import com.stockflow.contracts.OrderConfirmed;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * Flow audit L4: an order confirmed is Sales' to place - its customer's Sales owner (or the cover, or the Sales Managers
 * when it has no owner) is told at once to choose the shipping warehouse, instead of at the next run of the hourly
 * follow-up, which stays as the safety net under the same dedupe key. After the commit that confirmed it, so a
 * confirmation rolled back tells nobody; the warehouse is read now, so an order whose warehouse was chosen meanwhile is
 * told nothing. A redelivered event posts nothing new (the inbox is idempotent on the key).
 */
@Component
class OrderConfirmedNotices {

    private final OrderRepository orders;
    private final SalesFollowUpService followUps;

    OrderConfirmedNotices(OrderRepository orders, SalesFollowUpService followUps) {
        this.orders = orders;
        this.followUps = followUps;
    }

    @ApplicationModuleListener
    public void on(OrderConfirmed event) {
        orders.findById(new OrderId(event.orderId())).ifPresent(order -> followUps.orderConfirmed(event.orderId(),
                event.orderNumber(), event.customerId(), order.shippingWarehouseId() != null));
    }
}
