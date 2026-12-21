package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.error.NotFoundException;
import com.stockflow.design.spi.ProjectDeals;
import com.stockflow.order.internal.domain.MergeTargets;
import com.stockflow.order.internal.domain.Quote;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.repository.QuoteSearch;
import com.stockflow.order.internal.repository.QuoteSearch.DealLineRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The order module's answer to {@link ProjectDeals}: the quotes of a project still in play and the orders they became,
 * read in one statement ({@link QuoteSearch#projectDealLines}) and grouped here. A SENT quote past its validity is not in
 * play: it has expired, whatever the nightly job has stored yet.
 */
@Component
class ProjectDealsAdapter implements ProjectDeals {

    /** A contract one side has signed: asking again for its designs is a reorder (flow audit 2026-12-03 §3.2 rule 3). */
    private static final Set<String> SIGNED = Set.of("CUSTOMER_SIGNED", "SIGNED");

    private final QuoteSearch quotes;
    private final QuoteService quoteService;
    private final com.stockflow.order.internal.repository.PricingRequestQueries pricing;

    private final java.time.Clock clock;

    ProjectDealsAdapter(QuoteSearch quotes, QuoteService quoteService,
                        com.stockflow.order.internal.repository.PricingRequestQueries pricing, java.time.Clock clock) {
        this.pricing = pricing;
        this.quotes = quotes;
        this.quoteService = quoteService;
        this.clock = clock;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, List<Deal>> liveDeals(Collection<UUID> projectIds, Instant now) {
        Objects.requireNonNull(now, "now");
        if (projectIds == null || projectIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, List<DealLineRow>> byQuote = new LinkedHashMap<>();
        for (DealLineRow row : quotes.projectDealLines(projectIds)) {
            if (row.status() == QuoteStatus.SENT && !now.isBefore(row.validUntil())) {
                continue;
            }
            byQuote.computeIfAbsent(row.quoteId(), id -> new ArrayList<>()).add(row);
        }
        Map<UUID, List<Deal>> deals = new LinkedHashMap<>();
        byQuote.values().forEach(rows -> {
            DealLineRow first = rows.getFirst();
            List<DealLine> lines = rows.stream().filter(r -> r.sku() != null && r.cartons() != null)
                    .map(r -> new DealLine(r.sku(), r.cartons())).toList();
            deals.computeIfAbsent(first.projectId(), id -> new ArrayList<>()).add(new Deal(stage(first),
                    first.quoteId(), first.quoteNumber(), first.quoteVersion(), first.status().name(),
                    first.sentAt() != null, first.validUntil(), first.deliveryAddressId(), first.deliveryLabel(),
                    first.orderId(), first.orderNumber(), first.contractStatus(), lines,
                    MergeTargets.refusal(new MergeTargets.Target(first.status(), false, false, false,
                            first.orderStatus(), first.contractStatus())),
                    first.status() == QuoteStatus.CONVERTED ? first.supplementQuoteId() : null,
                    first.status() == QuoteStatus.CONVERTED ? first.supplementNumber() : null));
        });
        // Quote rework 18/12: a pricing request not quoted yet is a deal at stage PRICING, which takes no merge ask.
        Map<UUID, List<com.stockflow.order.internal.repository.PricingRequestQueries.PricingDealLine>> byRequest =
                new LinkedHashMap<>();
        pricing.pricingDealLines(projectIds).forEach(line ->
                byRequest.computeIfAbsent(line.pricingRequestId(), id -> new ArrayList<>()).add(line));
        byRequest.values().forEach(rows -> {
            var first = rows.getFirst();
            deals.computeIfAbsent(first.projectId(), id -> new ArrayList<>()).add(new Deal(Stage.PRICING,
                    first.pricingRequestId(), first.requestNumber(), first.version(), first.status(), false, null,
                    first.deliveryAddressId(), first.deliveryLabel(), null, null, null,
                    rows.stream().map(r -> new DealLine(r.sku(), r.cartons())).toList(), "PRICING", null, null));
        });
        return deals;
    }

    /**
     * Flow audit 2026-12-03 §4.3 step 3, under the customer's request lock (L1): the quote locked FOR UPDATE, its version
     * the one the customer chose from, the §4.2 table ({@link MergeTargets}) and the address. A quote sent and still
     * valid is asked to change for the customer, so it waits for Sales instead of being accepted as it stands. A quote
     * converted into an order takes the ask in the order's open supplementary quote (§6), or in one Sales open when they
     * merge; its address is the order's as it is now (audit round 2 Q2, QuoteService#mergeAddressRefusal).
     */
    @Override
    @Transactional
    public MergeTarget askMerge(MergeAsk ask) {
        Quote quote = quoteService.lockForMerge(ask.quoteId());
        if (!quote.customerId().equals(ask.customerId()) || !ask.projectId().equals(quote.projectId())) {
            throw new NotFoundException("quote", ask.quoteId());
        }
        long version = quoteService.versionOf(quote);
        if (version != ask.quoteVersion()) {
            throw new BusinessException(ErrorCode.QUOTE_MERGE_TARGET_CHANGED, "Quote %s changed since version %d (now %d)"
                    .formatted(quote.quoteNumber(), ask.quoteVersion(), version), List.of(),
                    Map.of("quoteVersion", version), "refusal.quote.mergeTargetChanged", quote.quoteNumber());
        }
        Instant now = clock.instant();
        if (quote.status() == QuoteStatus.CONVERTED && quote.convertedOrderId() != null && orderRows != null) {
            // Owner decision 2026-12-04 (Q3): the order locked after its quote (L2, as opening a supplement does), so
            // the contract's state is judged after any signature or send in flight - which take the order's lock and
            // refuse while this ask waits - and never beside it.
            orderRows.findByIdForUpdate(new com.stockflow.order.internal.domain.OrderId(quote.convertedOrderId()));
        }
        String refusal = MergeTargets.refusal(target(quote, now));
        if (refusal == null && quote.offer() != null) {
            refusal = quoteService.mergeAddressRefusal(quote, ask.addressKey());   // audit round 2 Q2
        }
        if (refusal != null) {
            throw QuoteService.mergeTargetInvalid(quote, refusal);
        }
        if (quote.status() == QuoteStatus.CONVERTED) {
            // §6.3: the ask goes into the order's supplementary quote; one the customer was sent is asked to change
            // for them, as a sent quote is (locks: the base quote, then the supplement).
            quoteService.openSupplementOf(quote).filter(s -> s.status() == QuoteStatus.SENT)
                    .ifPresent(s -> quoteService.requestChangesForMerge(s, ask.customerUserId(), ask.feedback()));
            return new MergeTarget(quote.id(), null, null, null, quote.quoteNumber());
        }
        if (quote.status() == QuoteStatus.SENT) {
            quoteService.requestChangesForMerge(quote, ask.customerUserId(), ask.feedback());
        }
        return new MergeTarget(quote.id(), quote.id(), quote.quoteNumber(), quote.status().name(),
                quote.quoteNumber());
    }

    /** The orders a converted quote became, locked before the merge is judged (Q3); set after construction. */
    private com.stockflow.order.internal.domain.OrderRepository orderRows;

    @org.springframework.beans.factory.annotation.Autowired
    void orderRows(com.stockflow.order.internal.domain.OrderRepository orderRows) {
        this.orderRows = orderRows;
    }

    @Override
    @Transactional(readOnly = true)
    public UUID dealQuoteOf(UUID quoteId) {
        return quoteId == null ? null : quotes.baseOfSupplement(quoteId).orElse(quoteId);
    }

    private MergeTargets.Target target(Quote quote, Instant now) {
        QuoteSearch.OrderOfQuote order = quote.status() == QuoteStatus.CONVERTED
                ? quotes.orderOfQuote(quote.id()).orElse(null) : null;
        return new MergeTargets.Target(quote.status(), false, quote.projectId() == null,
                quote.statusAt(now) == QuoteStatus.EXPIRED, order == null ? null : order.orderStatus(),
                order == null ? null : order.contractStatus());
    }

    private static Stage stage(DealLineRow row) {
        if (row.status() != QuoteStatus.CONVERTED) {
            return Stage.OPEN_QUOTE;
        }
        return row.contractStatus() != null && SIGNED.contains(row.contractStatus())
                ? Stage.SIGNED_CONTRACT : Stage.UNSIGNED_ORDER;
    }
}
