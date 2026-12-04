package com.stockflow.order.internal.service;

import com.stockflow.contracts.OrderCancelled;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * Flow audit 2026-12-03 §6.5: a supplementary quote changes one order, so it goes with that order - cancelled when
 * the order is. After the order's commit, in a transaction of its own: the cancellation must not wait for, or be
 * rolled back by, the quote. Idempotent: a redelivery finds no supplement open and does nothing.
 *
 * <p>Audit round 2 Q8: a merge ask waiting on the quote the order came from can never be merged any more - the system
 * declines it first, saying the order was cancelled (the request locks before the quote, L2), so it does not wait for
 * ever.</p>
 */
@Component
class SupplementFollowsOrder {

    private final QuoteService quotes;

    SupplementFollowsOrder(QuoteService quotes) {
        this.quotes = quotes;
    }

    @ApplicationModuleListener
    public void on(OrderCancelled event) {
        quotes.declineMergeAsksOfCancelledOrder(event.orderId(), event.orderNumber());
        quotes.cancelOpenSupplement(event.orderId(), event.orderNumber(), event.cancelledAt());
    }
}
