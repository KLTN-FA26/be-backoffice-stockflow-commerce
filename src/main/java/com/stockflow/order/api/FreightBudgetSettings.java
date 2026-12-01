package com.stockflow.order.api;

import java.math.BigDecimal;

/**
 * The two figures of the vehicle budget as they stand now (VC-4, VC-12, VC-14; HOP-DONG-API §4.1): the contingency a
 * quote's budget adds to the price of its vehicles, and the threshold above a trip's budget at which a booking waits for
 * the Sales Manager. The Sales Manager keeps them in the order module, beside the quotes they price; fulfillment reads
 * the threshold when a vehicle is booked, so it is published here.
 *
 * <p>Whoever uses a value snapshots it - on the estimate, on the booked load, on the review - so a later change moves
 * nothing already reckoned. Read in the caller's transaction, when there is one.</p>
 */
public interface FreightBudgetSettings {

    /**
     * @param contingencyPercent      0..100, 2 decimals (VC-4)
     * @param overrunThresholdPercent 0..100, 2 decimals; 0 = every price at or above the budget needs approval (VC-12)
     * @param version                 the row's version, which an update must name
     */
    record Current(BigDecimal contingencyPercent, BigDecimal overrunThresholdPercent, long version) {
    }

    /** The values in force. */
    Current current();
}
