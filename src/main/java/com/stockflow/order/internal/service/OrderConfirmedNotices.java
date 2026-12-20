package com.stockflow.order.internal.service;

import com.stockflow.contracts.OrderConfirmed;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * An order just confirmed is placed: first at its quote's warehouse, by the system (owner decision 2026-12-06,
 * {@link QuotedShippingWarehouse}); only when that could not be done are the Production Coordinators - whoever may
 * choose the shipping warehouse, {@link SalesFollowUpService#CHOOSES_WAREHOUSE} - told at once to choose it (flow audit
 * L4; owner 21/12: Sales no longer choose it), instead of at the next run of the hourly follow-up, which stays as the
 * safety net under the same dedupe key.
 *
 * <p>One listener for both, in that order, so the notice is never sent for an order the system has just placed - two
 * listeners of the event run in no fixed order. After the commit that confirmed it, so a confirmation rolled back
 * places and tells nothing. The choice runs in a transaction of its own and any failure of it is logged and taken as
 * "not chosen": it never fails the listener, and the confirmation and the receipt behind it stand whatever happens
 * here. The warehouse is read afterwards, so an order placed meanwhile - by the system or by a coordinator - is told
 * nothing.
 * A redelivered event chooses nothing (the order has its warehouse) and posts nothing new (the inbox is idempotent on
 * the key).</p>
 */
@Component
class OrderConfirmedNotices {

    private static final Logger log = LoggerFactory.getLogger(OrderConfirmedNotices.class);

    private final OrderRepository orders;
    private final SalesFollowUpService followUps;
    private final QuotedShippingWarehouse quotedWarehouse;

    OrderConfirmedNotices(OrderRepository orders, SalesFollowUpService followUps,
                          QuotedShippingWarehouse quotedWarehouse) {
        this.orders = orders;
        this.followUps = followUps;
        this.quotedWarehouse = quotedWarehouse;
    }

    @ApplicationModuleListener
    public void on(OrderConfirmed event) {
        if (choseQuotedWarehouse(event)) {
            return;
        }
        orders.findById(new OrderId(event.orderId())).ifPresent(order -> followUps.orderConfirmed(event.orderId(),
                event.orderNumber(), event.customerId(), order.shippingWarehouseId() != null));
    }

    private boolean choseQuotedWarehouse(OrderConfirmed event) {
        try {
            return quotedWarehouse.chooseForConfirmed(event.orderId());
        } catch (com.stockflow.common.error.BusinessException refused) {
            // A business refusal (the warehouse closed, the order moved on): what the coordinator is told to do by hand.
            log.warn("Order {}: its quote's warehouse was not chosen ({}: {}); a coordinator chooses it by hand",
                    event.orderNumber(), refused.errorCode(), refused.getMessage());
            return false;
        } catch (RuntimeException e) {
            log.warn("Order {}: choosing its quote's warehouse failed; a coordinator chooses it by hand",
                    event.orderNumber(), e);
            return false;
        }
    }
}
