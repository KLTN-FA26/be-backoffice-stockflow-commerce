package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.error.NotFoundException;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.design.api.QuoteRequests;
import com.stockflow.order.internal.domain.Quote;
import com.stockflow.order.internal.domain.QuoteAbsorption;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.Quotes.QuoteView;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Sales answer a customer's merge ask on a quote (flow audit 2026-12-03 §4.4): absorb its lines into the quote, or
 * decline it with a reason the customer reads.
 *
 * <p><b>Lock order L2:</b> design_project → the request ({@link QuoteRequests#lockMergeAsk}) → the quote FOR UPDATE.
 * The customer's ask takes the same request before the same quote (L1), so the two queue rather than cross. Two
 * salespeople absorbing one ask queue on the request: the second finds it ABSORBED into this quote and gets the quote
 * back, changing nothing.</p>
 */
@Service
@Transactional
public class QuoteMergeService {

    private final QuoteRequests requests;
    private final QuoteService quotes;
    private final CustomerOwnership ownership;
    private final com.stockflow.order.internal.domain.QuoteRepository quoteRows;

    QuoteMergeService(QuoteRequests requests, QuoteService quotes, CustomerOwnership ownership,
                      com.stockflow.order.internal.domain.QuoteRepository quoteRows) {
        this.quoteRows = quoteRows;
        this.requests = requests;
        this.quotes = quotes;
        this.ownership = ownership;
    }

    /**
     * Merges the ask's lines into the quote it names (§4.4 steps 1-8): the quote at {@code version}, which must be a
     * draft (one waiting for its price review has the review withdrawn) or asked to change (reopened); its lines planned
     * by {@link QuoteAbsorption}; the request closed as merged, its card and the customer told.
     *
     * @throws BusinessException 404 for no merge ask on this quote; 409 {@code QUOTE_MERGE_ASK_NOT_PENDING} for one
     *         decided otherwise; 409 {@code OPTIMISTIC_LOCK} for a quote changed since {@code version}; 409
     *         {@code QUOTE_MERGE_CONVERT_FIRST} for an accepted quote; 409 {@code QUOTE_MERGE_TARGET_INVALID} for one
     *         that takes no merge now; the edit's own refusals (an inactive SKU, an inactive customer)
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "quote", resourceId = "#quoteId")
    public QuoteView absorb(CurrentUser staff, UUID quoteId, UUID requestId, long version) {
        ScopeGuards.requireBackOffice(staff);
        QuoteRequests.MergeAsk ask = lockAsk(quoteId, requestId);
        if ("ABSORBED".equals(ask.state())) {
            // §10 row 3: merged already - by this click's twin or another salesperson - the quote it went into.
            Quote into = quotes.lockForMerge(ask.mergedIntoQuoteId());
            return quotes.backOfficeView(into);
        }
        requirePending(ask);
        Quote quote = quotes.lockForMerge(ask.quoteId());
        ownership.requireMayActFor(staff, quote.customerId());
        long current = quotes.versionOf(quote);
        if (current != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "Quote %s changed since version %d (now %d)"
                    .formatted(quote.quoteNumber(), version, current))
                    .localized("refusal.quote.changed", quote.quoteNumber());
        }
        List<QuoteAbsorption.Asked> lines = ask.lines().stream().map(line -> {
            if (line.customerSku() == null) {
                throw new BusinessException(ErrorCode.DESIGN_NOT_APPROVED, "Design " + line.designId()
                        + " has no SKU yet", List.of(), Map.of("designIds", List.of(line.designId().toString())),
                        "refusal.quote.mergeDesignNotApproved");
            }
            return new QuoteAbsorption.Asked(line.customerSku(), line.cartons(), line.onExisting() == null ? null
                    : QuoteAbsorption.OnExisting.valueOf(line.onExisting()));
        }).toList();
        if (quote.status() == QuoteStatus.CONVERTED) {
            // §4.4 step 3, §6.3: a converted quote takes the merge in its order's supplementary quote.
            Quote supplement = quotes.absorbIntoSupplement(staff, quote, requestId, lines);
            // Plan 2 of 2026-12-04, section C: the dates the ask suggested join the order's quote's, for its contract.
            quoteRows.suggestDeliveryDates(quote.id(), ask.desiredDeliveryDates());
            requests.closeMerged(requestId, supplement.id(), staff.userId());
            return quotes.backOfficeView(supplement);
        }
        QuoteView view = quotes.absorb(staff, quote, requestId, lines, ask.desiredDeliveryDate(),
                ask.deliveryAddressId());
        quoteRows.suggestDeliveryDates(quote.id(), ask.desiredDeliveryDates());
        requests.closeMerged(requestId, quote.id(), staff.userId());
        return view;
    }

    /**
     * Declines the ask, saying why (§4.4): it becomes the ordinary request of its address, or closes when that address
     * has one open (Q12). A quote the system asked to change for the customer stays CHANGES_REQUESTED; Sales reopen
     * and send it again as usual.
     *
     * @throws BusinessException 404 for no merge ask on this quote; 409 {@code QUOTE_MERGE_ASK_NOT_PENDING} once decided;
     *         400 for a blank reason
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "quote", resourceId = "#quoteId")
    public QuoteView decline(CurrentUser staff, UUID quoteId, UUID requestId, String reason) {
        ScopeGuards.requireBackOffice(staff);
        QuoteRequests.MergeAsk ask = lockAsk(quoteId, requestId);
        requirePending(ask);
        ownership.requireMayActFor(staff, ask.customerId());
        requests.declineMerge(requestId, reason, staff.userId());
        return quotes.get(staff, ask.quoteId());
    }

    private QuoteRequests.MergeAsk lockAsk(UUID quoteId, UUID requestId) {
        Objects.requireNonNull(quoteId, "quoteId");
        QuoteRequests.MergeAsk ask = requests.lockMergeAsk(Objects.requireNonNull(requestId, "requestId"))
                .orElseThrow(() -> new NotFoundException("merge ask", requestId));
        if (!ask.quoteId().equals(quoteId)) {
            throw new NotFoundException("merge ask", requestId);
        }
        return ask;
    }

    private static void requirePending(QuoteRequests.MergeAsk ask) {
        if (!ask.pending()) {
            throw new BusinessException(ErrorCode.QUOTE_MERGE_ASK_NOT_PENDING, "Merge ask " + ask.requestId()
                    + " is " + ask.state()).localized("refusal.quote.mergeAskNotPending");
        }
    }
}
