package com.stockflow.order.api;

import java.math.BigDecimal;

/**
 * The figure of the vehicle budget as it stands now (VC-4, VC-14; HOP-DONG-API §4.1): the contingency a quote's
 * budget adds to the price of its vehicles. The Sales Manager keeps it in the order module, beside the quotes it prices.
 * (The overrun threshold of VC-12 went with the trip budget's approval, owner decision 2026-12-02, Q7.)
 *
 * <p>Whoever uses a value snapshots it - on the estimate, on the booked load, on the review - so a later change moves
 * nothing already reckoned. Read in the caller's transaction, when there is one.</p>
 */
public interface FreightBudgetSettings {

    /**
     * @param contingencyPercent      0..100, 2 decimals (VC-4)
     * @param version                 the row's version, which an update must name
     */
    record Current(BigDecimal contingencyPercent, long version) {
    }

    /** The values in force. */
    Current current();
}
