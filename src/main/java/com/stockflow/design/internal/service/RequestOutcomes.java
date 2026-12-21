package com.stockflow.design.internal.service;

import com.stockflow.design.internal.domain.QuoteRequestStatus;
import com.stockflow.design.spi.RequestQuotes;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * How a closed quote request ended (R5-5), so the customer who reads "closed" also reads the quote that answered it:
 * {@code QUOTED} when Sales drew a quote from it, {@code CLOSED_BY_STAFF} when a salesperson closed it without one.
 * A request that closed because it was emptied (the customer dropped its last line, or deleted the last design on it)
 * has no outcome. A request whose quote the chat card drew before quotes named their request (PR #390, 2026-11-20) is
 * not found and reads {@code CLOSED_BY_STAFF}; a database rebuilt since holds none. Only project quote requests have
 * outcomes: the request on a single design is gone (owner decision 2026-12-01).
 *
 * <p>The customer is given the quote only once it was sent: before that it is Sales' working copy, which they cannot
 * open; the outcome still reads {@code QUOTED}. A draft cancelled before it was ever sent answered nothing: the request
 * reads {@code CLOSED_BY_STAFF} (LC-3). A quote withdrawn after it was sent still answered it.</p>
 */
@Component
public class RequestOutcomes {

    public static final String QUOTED = "QUOTED";
    public static final String CLOSED_BY_STAFF = "CLOSED_BY_STAFF";
    /** Flow audit 2026-12-03 §4.1: Sales merged the request into a quote (the one it asked, or its supplement). */
    public static final String MERGED = "MERGED";

    /**
     * @param closedOutcome null while the request is open, and for one the system closed
     * @param pricingRequestId the pricing request Sales confirmed from it (quote rework 2026-12-18), null on the
     *                         customer's copy and when none
     */
    public record Outcome(String closedOutcome, UUID quoteId, String quoteNumber, UUID pricingRequestId,
                          String pricingRequestNumber, String pricingStatus) {

        public static final Outcome NONE = new Outcome(null, null, null);

        public Outcome(String closedOutcome, UUID quoteId, String quoteNumber) {
            this(closedOutcome, quoteId, quoteNumber, null, null, null);
        }
    }

    /** A request as far as its outcome goes. */
    public record Closed(UUID requestId, QuoteRequestStatus status, UUID closedBy, UUID mergedIntoQuoteId) {

        /** A request never merged. */
        public Closed(UUID requestId, QuoteRequestStatus status, UUID closedBy) {
            this(requestId, status, closedBy, null);
        }
    }

    private final ObjectProvider<RequestQuotes> quotes;

    RequestOutcomes(ObjectProvider<RequestQuotes> quotes) {
        this.quotes = quotes;
    }

    /** By request id, for project quote requests; one statement for all of them. */
    public Map<UUID, Outcome> ofProjectRequests(Collection<Closed> requests, boolean forCustomer) {
        List<UUID> closed = requests.stream().filter(r -> r.status() == QuoteRequestStatus.CLOSED)
                .map(Closed::requestId).distinct().toList();
        if (closed.isEmpty()) {
            return Map.of();
        }
        RequestQuotes source = quotes.getIfAvailable();
        Map<UUID, RequestQuotes.Answer> answers = source == null ? Map.of() : source.ofProjectRequests(closed);
        Map<UUID, RequestQuotes.Answer> merged = quotes(requests.stream().map(Closed::mergedIntoQuoteId).toList());
        Map<UUID, Outcome> outcomes = new HashMap<>();
        for (Closed request : requests) {
            if (request.status() != QuoteRequestStatus.CLOSED) {
                continue;
            }
            if (request.mergedIntoQuoteId() != null) {
                // §4.1: the number shown to the customer only once that quote was sent, as for QUOTED.
                RequestQuotes.Answer into = merged.get(request.mergedIntoQuoteId());
                boolean shown = into != null && (!forCustomer || into.sent());
                outcomes.put(request.requestId(), new Outcome(MERGED, shown ? into.quoteId() : null,
                        shown ? into.quoteNumber() : null));
                continue;
            }
            RequestQuotes.Answer answer = answers.get(request.requestId());
            if (answer != null && answer.quoteId() == null) {
                // Quote rework 2026-12-18 (HOP-DONG-API §10): Sales confirmed a pricing request from it - answered,
                // as by a quote, unless that request was cancelled with no quote drawn.
                boolean cancelled = "CANCELLED".equals(answer.pricingStatus());
                outcomes.put(request.requestId(), new Outcome(cancelled ? CLOSED_BY_STAFF : QUOTED, null, null,
                        forCustomer ? null : answer.pricingRequestId(),
                        forCustomer ? null : answer.pricingRequestNumber(),
                        forCustomer ? null : answer.pricingStatus()));
            } else if (answer != null && answer.withdrawn()) {
                // LC-3: a draft cancelled before it was sent answered nothing; Sales closed the request.
                outcomes.put(request.requestId(), new Outcome(CLOSED_BY_STAFF, null, null));
            } else if (answer != null) {
                boolean shown = !forCustomer || answer.sent();
                outcomes.put(request.requestId(), new Outcome(QUOTED, shown ? answer.quoteId() : null,
                        shown ? answer.quoteNumber() : null, forCustomer ? null : answer.pricingRequestId(),
                        forCustomer ? null : answer.pricingRequestNumber(),
                        forCustomer ? null : answer.pricingStatus()));
            } else if (request.closedBy() != null) {
                outcomes.put(request.requestId(), new Outcome(CLOSED_BY_STAFF, null, null));
            }
        }
        return outcomes;
    }

    /** The quotes by id, one statement; nulls ignored. */
    public Map<UUID, RequestQuotes.Answer> quotes(Collection<UUID> quoteIds) {
        List<UUID> ids = quoteIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        RequestQuotes source = quotes.getIfAvailable();
        return ids.isEmpty() || source == null ? Map.of() : source.ofQuotes(ids);
    }
}
