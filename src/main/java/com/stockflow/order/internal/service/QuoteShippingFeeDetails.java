package com.stockflow.order.internal.service;

import java.util.Optional;
import java.util.UUID;

/**
 * The shipping fee by distance band x m3 a quote's budget estimates priced (pricing plan 2026-12-03 section 2; owner
 * decision Q3: the customer sees the detail), read for the quote's view.
 */
interface QuoteShippingFeeDetails {

    /**
     * The newest on-demand budget estimate's figures, for Sales.
     *
     * @param offer the quote's shipping now - its SHIPPING_FEE, shown beside them, and its lines' surcharges per batch
     *              (pricing round 2 item 11: what each batch is charged)
     */
    Optional<Quotes.ShippingFeeDetail> latest(UUID quoteId, QuoteShippingSnapshots.SentFreight offer);

    /** The figures kept when {@code revision} was sent: what the customer accepts. */
    Optional<Quotes.ShippingFeeDetail> sent(UUID quoteId, int revision, QuoteShippingSnapshots.SentFreight offer);
}
