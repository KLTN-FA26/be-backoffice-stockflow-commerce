package com.stockflow.order.internal.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The sent quotes whose customer is reminded that they expire soon (quote follow-up A1), and the record that they were:
 * {@code ordering.quote_expiry_reminder}, one row per revision sent.
 */
public interface QuoteExpiryReminders {

    /** A revision just marked reminded. */
    record Reminded(UUID quoteId, String quoteNumber, UUID customerId, int revision, Instant validUntil) { }

    /**
     * Marks reminded, and returns, the SENT quotes still valid at {@code now}, valid until {@code validUntilBy} or
     * earlier and sent at or before {@code sentBy}, whose revision was not reminded yet - the soonest to expire first,
     * at most {@code limit}. Picking and marking are one statement, so two runs never return the same revision.
     */
    List<Reminded> markDue(Instant now, Instant validUntilBy, Instant sentBy, int limit);
}
