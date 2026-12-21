package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.error.NotFoundException;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.contracts.QuoteDrawnFromRequest;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.domain.PricingRequestSource;
import com.stockflow.order.internal.domain.QuoteRepository;
import com.stockflow.order.internal.repository.PricingRequestQueries;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * "Tạo báo giá" from a COSTED pricing request (quote rework 18/12; THIET-KE-BE §1.5, HOP-DONG-API 6.1): the only way a
 * standard quote is born. Lock order "draw quote" of §3: the request's row, then the quote's request key, then the
 * insert - the one path taking request before quote, because the quote does not exist yet.
 *
 * <p>Idempotent: while the request has a live quote (any but one cancelled before it was ever sent), a second press
 * answers that quote. A quote cancelled unsent gave the request back (QUOTED to COSTED), and the next draw is a new
 * quote: the quote's request key counts the quotes the request has had, so it is stable for a retry of one draw and
 * new for the next.</p>
 */
@Service
@Transactional
public class QuoteFromPricingRequestService {

    /** What a draw answered, and whether it drew the quote now (201) or found it (200). */
    public record Drawn(Quotes.QuoteView quote, boolean created) {
    }

    private final PricingRequestRepository requests;
    private final PricingRequestQueries queries;
    private final QuoteRepository quotes;
    private final QuoteService quoteService;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    QuoteFromPricingRequestService(PricingRequestRepository requests, PricingRequestQueries queries,
                                   QuoteRepository quotes, QuoteService quoteService,
                                   ApplicationEventPublisher events, Clock clock) {
        this.requests = requests;
        this.queries = queries;
        this.quotes = quotes;
        this.quoteService = quoteService;
        this.events = events;
        this.clock = clock;
    }

    /**
     * @param validUntil null for 14 days from now
     * @throws BusinessException 404; 409 {@code PRICING_REQUEST_NOT_COSTED}, {@code CUSTOMER_OWNED_BY_OTHER_SALES};
     *                           422 {@code PRICING_REQUEST_SOURCE_INVALID} for a SUPPLEMENT request (it opens a
     *                           supplementary quote, 6.5)
     */
    public Drawn draw(CurrentUser user, UUID pricingRequestId, Instant validUntil) {
        ScopeGuards.requireBackOffice(user);
        PricingRequest request = requests.findForUpdate(pricingRequestId)
                .orElseThrow(() -> new NotFoundException("pricing-request", pricingRequestId));
        PricingRequestQueries.LiveQuote live = queries.liveQuotes(List.of(pricingRequestId)).get(pricingRequestId);
        if (live != null) {
            return new Drawn(quoteService.get(user, live.quoteId()), false);
        }
        if (request.source() == PricingRequestSource.SUPPLEMENT) {
            throw new BusinessException(ErrorCode.PRICING_REQUEST_SOURCE_INVALID, "Pricing request "
                    + request.requestNumber() + " is a supplement: it opens a supplementary quote of its order");
        }
        request.requireCosted();
        UUID key = requestKeyOf(pricingRequestId, queries.quoteCount(pricingRequestId));
        quotes.lockRequest(key);
        Quotes.QuoteView drawn = quoteService.drawUp(user, request, key, validUntil);
        Instant now = clock.instant();
        request.quoted(now);
        requests.save(request);
        if (request.source() == PricingRequestSource.QUOTE_REQUEST && request.sourceQuoteRequestId() != null) {
            // The chat's QUOTE_REQUEST card shows the quote number once drawn (HOP-DONG-API 6.9).
            events.publishEvent(new QuoteDrawnFromRequest(drawn.id(), drawn.quoteNumber(), request.customerId(),
                    "PROJECT", request.sourceQuoteRequestId(), user.userId(), now));
        }
        return new Drawn(quoteService.get(user, drawn.id()), true);
    }

    /** The quote's request key: the request and how many quotes it has had (a cancelled-unsent one counts). */
    static UUID requestKeyOf(UUID pricingRequestId, int quotesBefore) {
        return UUID.nameUUIDFromBytes(("quote-of-pricing-request:" + pricingRequestId + ":" + quotesBefore)
                .getBytes(StandardCharsets.UTF_8));
    }
}
