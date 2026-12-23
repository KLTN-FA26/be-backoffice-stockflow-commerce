package com.stockflow.order.internal.service;

import com.stockflow.contracts.PlateCostsChanged;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * Brings the draft quotes charging plates whose cost moved to that cost ({@link Quotes#followPlateCosts}): a draft drawn
 * before the plate price was known gets its plate fee without Sales opening and saving it, and the total on their screen
 * is the one a send would take. Not in the transaction that moved the cost, which holds the plate locks.
 */
@Component
class QuotePlateCostListener {

    private static final Logger log = LoggerFactory.getLogger(QuotePlateCostListener.class);

    private final Quotes quotes;

    QuotePlateCostListener(Quotes quotes) {
        this.quotes = quotes;
    }

    @ApplicationModuleListener
    public void on(PlateCostsChanged changed) {
        int moved = quotes.followPlateCosts(changed.plateSetIds());
        if (moved > 0) {
            log.info("{} plate set(s) changed cost: {} draft quote(s) follow", changed.plateSetIds().size(), moved);
        }
    }
}
