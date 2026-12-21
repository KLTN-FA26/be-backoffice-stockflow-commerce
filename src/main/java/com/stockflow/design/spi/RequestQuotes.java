package com.stockflow.design.spi;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * The quote Sales drew up from a customer's quote request, if any (R5-5: a closed request links to the quote that
 * answered it). Implemented by {@code order}: a quote drawn from a request carries a request id derived from it, so the
 * same request always names the same quote, whichever screen drew it.
 */
public interface RequestQuotes {

    /**
     * @param sent whether the quote was ever sent to the customer: before that it is Sales' working copy, which the
     *             customer cannot open
     * @param withdrawn the quote was cancelled before it was ever sent: Sales closed the request without answering it
     *                  (LC-3)
     * @param pricingRequestId the pricing request Sales confirmed from the request (quote rework 2026-12-18), its
     *                  newest live revision - or, with none live, its newest; null when none. With no quote yet
     *                  ({@code quoteId} null) the request is answered by it
     * @param pricingStatus that pricing request's status
     */
    record Answer(UUID quoteId, String quoteNumber, boolean sent, boolean withdrawn, UUID pricingRequestId,
                  String pricingRequestNumber, String pricingStatus) {

        /** A quote, with no pricing request named. */
        public Answer(UUID quoteId, String quoteNumber, boolean sent, boolean withdrawn) {
            this(quoteId, quoteNumber, sent, withdrawn, null, null, null);
        }
    }

    /**
     * The quote drawn from each of {@code requestIds} (project quote requests, the only kind since 2026-12-01), by
     * request id; none is absent.
     */
    Map<UUID, Answer> ofProjectRequests(Collection<UUID> requestIds);

    /**
     * The quotes {@code quoteIds} by id - the ones merge asks name and were merged into (flow audit 2026-12-03 §4.1) -
     * read in one statement; an id of no quote is absent.
     */
    Map<UUID, Answer> ofQuotes(Collection<UUID> quoteIds);
}
