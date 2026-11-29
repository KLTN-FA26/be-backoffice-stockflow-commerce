package com.stockflow.order.internal.service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Keeps the Sales shipping estimate of each quote revision sent (HOP-DONG-API-2 SE): what the trucks were reckoned at
 * when the customer received the offer, so Sales and the Sales Manager can later compare the price with what the
 * delivery takes. Staff only; never on the quote the customer sees.
 *
 * <p>Called by {@link QuoteService}, implemented by the estimate service of the same module, so sending a quote does not
 * depend on how the estimate is worked out.</p>
 */
public interface QuoteShippingSnapshots {

    /**
     * Called inside the transaction that makes the quote SENT ({@code POST /sending} and a {@code /price-approval} that
     * sends). Never throws for missing carton data: it records what is missing, because an estimate is advice and must
     * not stop an offer from going out.
     */
    void recordAtSend(UUID quoteId, int revision, Integer plannedDeliveryBatches, List<SentLine> lines,
                      UUID sentBy, Instant sentAt);

    /**
     * A line of the revision sent.
     *
     * @param sku     the customer's own SKU code
     * @param cartons how many cartons the line quotes
     */
    record SentLine(String sku, int cartons) {
    }
}
