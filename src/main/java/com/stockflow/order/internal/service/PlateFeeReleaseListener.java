package com.stockflow.order.internal.service;

import com.stockflow.contracts.OrderCancelled;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * B2.5 (KE-HOACH 3.11.5 "Đơn mang phí"; THIET-KE l): an order carrying a plate set's fee that is cancelled before the
 * set was made gives the making back - not charged any more, so the next quote of the SKU carries the plate fee again.
 * Cancelled once the set was made, the order keeps it: the plates exist, and what was paid for them is the
 * cancellation's settlement.
 *
 * <p>After the cancellation's commit, in a transaction of its own, retried by the event publication registry: the
 * cancellation must not wait for, or be rolled back by, the plate sets. Locks the order's row first, then the sets
 * ({@code plate-set:<sku>} advisory locks, sorted, then the rows) - the order the quote's conversion takes them in.
 * Idempotent: a set given back already no longer names the order. Until it has run, {@code PlateFeeRule} already reads
 * a fee order cancelled before the making as carrying nothing.</p>
 */
@Component
class PlateFeeReleaseListener {

    private static final Logger log = LoggerFactory.getLogger(PlateFeeReleaseListener.class);

    private final OrderRepository orders;
    private final PlateSetService plateSets;

    PlateFeeReleaseListener(OrderRepository orders, PlateSetService plateSets) {
        this.orders = orders;
        this.plateSets = plateSets;
    }

    @ApplicationModuleListener
    public void on(OrderCancelled cancelled) {
        orders.findByIdForUpdate(new OrderId(cancelled.orderId()));
        int released = plateSets.releaseFees(cancelled.orderId());
        if (released > 0) {
            log.info("Order {} cancelled before its plates were made: {} plate fee(s) to be charged again",
                    cancelled.orderNumber(), released);
        }
    }
}
