package com.stockflow.support;

import com.stockflow.common.security.CurrentUser;
import com.stockflow.order.internal.service.Quotes;
import java.util.UUID;

/**
 * Sends a draft quote for the integration tests that are about something else. Since the quote rework of 18/12
 * (ADR-0022) a quote drawn from a costed pricing request ({@link DrawnQuotes}) carries its address, batches and costs,
 * and the unit price includes the freight: there is no origin warehouse, surcharge or shipping estimate to make ready,
 * so a send is the send. Kept as the one seam the tests send through.
 */
public final class SendableQuotes {

    private final Quotes quotes;

    public SendableQuotes(Quotes quotes) {
        this.quotes = quotes;
    }

    /** {@code Quotes.send} as it stands. */
    public Quotes.QuoteView send(CurrentUser user, UUID quoteId, long version) {
        return quotes.send(user, quoteId, version);
    }

    /** The quote as it now is: a quote drawn from a costed request is ready as drawn. */
    public Quotes.QuoteView ready(CurrentUser user, Quotes.QuoteView draft) {
        return quotes.get(user, draft.id());
    }

    /** The quote as it now is: nothing is left to prepare for a send. */
    public Quotes.QuoteView prepare(CurrentUser user, Quotes.QuoteView draft) {
        return quotes.get(user, draft.id());
    }
}
