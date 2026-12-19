package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.error.NotFoundException;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.design.api.QuoteRequests;
import com.stockflow.order.internal.domain.DeliveryBatchSplit;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.PricingRequestSource;
import com.stockflow.order.internal.domain.Quote;
import com.stockflow.order.internal.domain.QuoteAbsorption;
import com.stockflow.order.internal.domain.QuoteLine;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.Quotes.QuoteView;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
    private final PricingRequestService pricing;

    QuoteMergeService(QuoteRequests requests, QuoteService quotes, CustomerOwnership ownership,
                      com.stockflow.order.internal.domain.QuoteRepository quoteRows, PricingRequestService pricing) {
        this.pricing = pricing;
        this.quoteRows = quoteRows;
        this.requests = requests;
        this.quotes = quotes;
        this.ownership = ownership;
    }

    /**
     * Absorbs the ask (§4.4 as reworked on 18/12, HOP-DONG-API 6.6): its lines are planned over the quote's
     * ({@link QuoteAbsorption}) and become a revision of the quote's pricing request (source MERGE), which goes through
     * routing and costing again; the quote stays DRAFT or CHANGES_REQUESTED and shows that revision as
     * {@code pricingRequest.pendingRevision} until Sales rebase it (6.3). On a converted quote they become a SUPPLEMENT
     * request of its order instead (D16), from which Sales open the supplementary quote once it is costed (6.5). The ask
     * closes as merged, its card and the customer told.
     *
     * @throws BusinessException 404 for no merge ask on this quote; 409 {@code QUOTE_MERGE_ASK_NOT_PENDING} for one
     *         decided otherwise; 409 {@code OPTIMISTIC_LOCK} for a quote changed since {@code version}; 409
     *         {@code QUOTE_MERGE_CONVERT_FIRST} for an accepted quote; 409 {@code QUOTE_MERGE_TARGET_INVALID} for one
     *         that takes no merge now; the request's own refusals (an inactive SKU, a design not approved)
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
        Map<String, UUID> designs = new java.util.HashMap<>();
        List<QuoteAbsorption.Asked> asked = ask.lines().stream().map(line -> {
            if (line.customerSku() == null) {
                throw new BusinessException(ErrorCode.DESIGN_NOT_APPROVED, "Design " + line.designId()
                        + " has no SKU yet", List.of(), Map.of("designIds", List.of(line.designId().toString())),
                        "refusal.quote.mergeDesignNotApproved");
            }
            designs.put(line.customerSku(), line.designId());
            return new QuoteAbsorption.Asked(line.customerSku(), line.cartons(), line.onExisting() == null ? null
                    : QuoteAbsorption.OnExisting.valueOf(line.onExisting()));
        }).toList();
        String reason = "Merged quote request " + requestId;
        if (quote.status() == QuoteStatus.CONVERTED) {
            // §4.4 step 3, D16: a converted quote takes the merge as a supplement request of its order.
            Order order = quotes.convertedOrderOf(quote);
            int batches = Optional.ofNullable(QuoteService.batchesOf(order, quote.offer().plannedDeliveryBatches()))
                    .orElse(1);
            Map<String, OrderLine> ordered = new java.util.HashMap<>();
            order.lines().forEach(line -> ordered.put(line.sku().code(), line));
            List<QuoteAbsorption.Planned> planned = QuoteAbsorption.plan(order.lines().stream()
                    .map(line -> new QuoteAbsorption.Current(line.sku().code(), line.cartons())).toList(), asked);
            List<PricingRequestService.LineInput> lines = planned.stream().filter(plan -> plan.changed() || plan.added())
                    .map(plan -> new PricingRequestService.LineInput(plan.sku(), designs.get(plan.sku()),
                            plan.cartons(), DeliveryBatchSplit.even(plan.cartons(), batches),
                            ordered.containsKey(plan.sku()) ? ordered.get(plan.sku()).id() : null))
                    .toList();
            UUID address = quote.offer().deliveryAddress() == null ? null
                    : quote.offer().deliveryAddress().addressId();
            pricing.create(staff, new PricingRequestService.Create(mergeKey(requestId),
                    PricingRequestSource.SUPPLEMENT, quote.customerId(), null, null, null, order.id().value(), batches,
                    null, List.of(), address, reason, lines));
            quoteRows.suggestDeliveryDates(quote.id(), ask.desiredDeliveryDates());
            requests.closeMerged(requestId, quote.id(), staff.userId());
            return quotes.backOfficeView(quote);
        }
        quotes.readyForMerge(staff, quote, requestId);
        Map<String, QuoteLine> bySku = new java.util.HashMap<>();
        quote.offer().lines().forEach(line -> bySku.put(line.sku().code(), line));
        int batches = Optional.ofNullable(quote.offer().plannedDeliveryBatches()).orElse(1);
        List<QuoteAbsorption.Planned> planned = QuoteAbsorption.plan(quote.offer().lines().stream()
                .map(line -> new QuoteAbsorption.Current(line.sku().code(), line.quantity())).toList(), asked);
        List<PricingRequestService.LineInput> lines = planned.stream().map(plan -> {
            QuoteLine kept = bySku.get(plan.sku());
            List<Integer> split = kept != null && !plan.changed() && kept.batchCartons() != null ? kept.batchCartons()
                    : DeliveryBatchSplit.even(plan.cartons(), batches);
            return new PricingRequestService.LineInput(plan.sku(), designs.get(plan.sku()), plan.cartons(), split,
                    null);
        }).toList();
        pricing.reviseForMerge(staff, quote.pricingRequestId(), requestId, lines, reason);
        quoteRows.suggestDeliveryDates(quote.id(), ask.desiredDeliveryDates());
        requests.closeMerged(requestId, quote.id(), staff.userId());
        return quotes.backOfficeView(quote);
    }

    /** The client key of the supplement request a merge ask makes: once per ask. */
    static UUID mergeKey(UUID mergeRequestId) {
        return UUID.nameUUIDFromBytes(("pricing-request-of-merge:" + mergeRequestId)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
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
