package com.stockflow.order.internal.service;

import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * Flow audit L5 / L7: after the holds of an order changed and committed, the people next in line are told
 * ({@link BatchStockNotices}). A separate bean so the call goes through the notices' transactional proxy.
 */
@Component
class OrderStockHeldListener {

    private final BatchStockNotices notices;

    OrderStockHeldListener(BatchStockNotices notices) {
        this.notices = notices;
    }

    @ApplicationModuleListener
    public void on(OrderStockHeld event) {
        notices.afterHolding(event.orderId());
    }
}
