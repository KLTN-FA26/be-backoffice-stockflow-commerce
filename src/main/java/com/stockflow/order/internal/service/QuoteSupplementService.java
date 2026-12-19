package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.order.internal.service.Quotes.QuoteView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Supplementary quotes (flow audit 2026-12-03 §6): the way an order whose contract nobody signed yet changes - lines
 * added, cartons changed, lines removed - through a quote the customer accepts, instead of an edit of the order or of
 * the contract. Its own entry point so the controller does not reach into {@link QuoteService}'s package methods; the
 * rules and the locks are {@code QuoteService.openSupplement}'s (the base quote, then the order).
 */
@Service
@Transactional
public class QuoteSupplementService {

    private final QuoteService quotes;

    QuoteSupplementService(QuoteService quotes) {
        this.quotes = quotes;
    }

    /**
     * §6.2: the supplementary quote of the order {@code baseQuoteId} became, drawn from the COSTED SUPPLEMENT pricing
     * request {@code pricingRequestId} of that order (D16; its added and changed lines), every other order line kept - or
     * the one already open (at most one per order, {@code uk_quote_supplement_live}).
     *
     * @throws com.stockflow.common.error.BusinessException 409 {@code QUOTE_SUPPLEMENT_NOT_ALLOWED} with
     *                                                      {@code details.reason}
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "quote", resourceId = "#result?.id()")
    public QuoteView open(CurrentUser user, UUID baseQuoteId, UUID requestId, Instant validUntil,
                          UUID pricingRequestId) {
        return quotes.openSupplement(user, baseQuoteId, requestId, validUntil, pricingRequestId);
    }
}
