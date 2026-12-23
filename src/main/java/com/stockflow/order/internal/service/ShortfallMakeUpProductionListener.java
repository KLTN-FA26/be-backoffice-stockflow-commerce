package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.contracts.ShortfallCardChanged;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * P7c (owner decision 12/12/2026; kltn-docs 17 §4.13 step 54a): a "Giao thiếu N thùng" card carried out as a make-up
 * whose warehouse cannot hold every missing carton gets a production order for the rest
 * ({@link ProductionOrderService#drawUpMakeUp}), after the execution committed - in its own transaction, so a refusal of
 * the draw-up (a SKU's print files gone, its warehouse not printing it) never undoes the execution. A refusal is logged and left
 * to the coordinator; the draw-up is idempotent, so the event delivered again draws nothing twice. A make-up cancelled
 * with the rest of its order stops that production order the same way ({@link ProductionOrderService#stopMakeUp}).
 */
@Component
class ShortfallMakeUpProductionListener {

    private static final Logger log = LoggerFactory.getLogger(ShortfallMakeUpProductionListener.class);

    private final ProductionOrderService productionOrders;

    ShortfallMakeUpProductionListener(ProductionOrderService productionOrders) {
        this.productionOrders = productionOrders;
    }

    @Async
    @TransactionalEventListener
    public void on(ShortfallCardChanged event) {
        if (!"EXECUTED".equals(event.status()) || event.choice() == null || !event.choice().startsWith("MAKE_UP")) {
            return;
        }
        try {
            // Owner 12/12/2026: a make-up cancelled with the rest stops its production order; one carried out draws
            // one up for what its warehouse lacks. Each a no-op for the other case.
            productionOrders.stopMakeUp(event.cardId());
            productionOrders.drawUpMakeUp(event.cardId());
        } catch (BusinessException refused) {
            log.warn("Order {}: no production order drawn up for the make-up of card {}: {}", event.orderNumber(),
                    event.cardId(), refused.errorCode());
        }
    }
}
