package com.stockflow.order.internal.service;

import com.stockflow.design.spi.RequestQuotes;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.repository.PricingRequestQueries;
import com.stockflow.order.internal.repository.QuoteSearch;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The order module's answer to {@link RequestQuotes}: each request's quote - since 18/12 the one drawn from the pricing
 * request Sales confirmed from it ({@link PricingRequestQueries#quotesOfQuoteRequests}); before, the one whose request
 * id the old direct path derived from it. A quote the chat card drew before that id existed (PR #390, 2026-11-20) named
 * its own card instead, so it is not found here.
 */
@Component
class RequestQuotesAdapter implements RequestQuotes {

    private final QuoteSearch quotes;
    private final PricingRequestQueries pricingRequests;

    RequestQuotesAdapter(QuoteSearch quotes, PricingRequestQueries pricingRequests) {
        this.quotes = quotes;
        this.pricingRequests = pricingRequests;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Answer> ofProjectRequests(Collection<UUID> requestIds) {
        if (requestIds == null || requestIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, UUID> askedBy = new HashMap<>();
        requestIds.stream().filter(Objects::nonNull).distinct()
                .forEach(id -> askedBy.put(legacyKeyOf(id), id));
        // Quote rework 2026-12-18: the pricing request Sales confirmed from each request, with or without its quote.
        Map<UUID, Map<String, Object>> priced = pricingRequests.ofQuoteRequests(askedBy.values());
        Map<UUID, Answer> answers = new HashMap<>();
        quotes.byRequestIds(askedBy.keySet()).forEach(found -> {
            UUID request = askedBy.get(found.requestId());
            Map<String, Object> p = priced.get(request);
            answers.put(request, new Answer(found.quoteId(), found.quoteNumber(), found.sentAt() != null,
                    found.sentAt() == null && QuoteStatus.CANCELLED.name().equals(found.status()),
                    p == null ? null : (UUID) p.get("id"), p == null ? null : (String) p.get("requestNumber"),
                    p == null ? null : (String) p.get("status")));
        });
        pricingRequests.quotesOfQuoteRequests(askedBy.values()).forEach((request, found) -> {
            Map<String, Object> p = priced.get(request);
            answers.put(request, new Answer(found.quoteId(), found.quoteNumber(), found.sentAt() != null,
                    found.sentAt() == null && QuoteStatus.CANCELLED.name().equals(found.status()),
                    p == null ? null : (UUID) p.get("id"), p == null ? null : (String) p.get("requestNumber"),
                    p == null ? null : (String) p.get("status")));
        });
        priced.forEach((request, p) -> answers.putIfAbsent(request, new Answer(null, null, false, false,
                (UUID) p.get("id"), (String) p.get("requestNumber"), (String) p.get("status"))));
        return answers;
    }

    /** The request id a quote drawn straight from a design request was given before 18/12. */
    static UUID legacyKeyOf(UUID quoteRequestId) {
        return UUID.nameUUIDFromBytes(("quote-from-request:PROJECT:" + quoteRequestId)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Answer> ofQuotes(Collection<UUID> quoteIds) {
        if (quoteIds == null || quoteIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Answer> answers = new HashMap<>();
        quotes.byIds(quoteIds.stream().filter(Objects::nonNull).distinct().toList()).forEach(found ->
                answers.put(found.quoteId(), new Answer(found.quoteId(), found.quoteNumber(), found.sentAt() != null,
                        found.sentAt() == null && QuoteStatus.CANCELLED.name().equals(found.status()))));
        return answers;
    }
}
