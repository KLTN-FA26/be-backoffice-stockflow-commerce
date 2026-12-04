package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.OrderAmendments;
import com.stockflow.order.internal.domain.QuoteRepository;
import com.stockflow.order.internal.repository.QuoteSearch;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What an order's detail says of its supplementary quotes (flow audit 2026-12-03 §6.4-§6.5): the ones applied to it,
 * oldest first, and the one still open. Without it the back office searched {@code /quotes?search=<base>-BS} and the
 * portal could not say why the order's total changed. Two reads, whatever the number of amendments.
 *
 * <p>The customer reads the applied ones - each changed the order they had accepted - and the open one only once it was
 * sent to them: a supplement Sales are still drawing up is their work, as a draft quote is.</p>
 */
@Service
@Transactional(readOnly = true)
public class OrderSupplementViews {

    private final OrderAmendments amendments;
    private final QuoteRepository quotes;
    private final QuoteSearch search;

    OrderSupplementViews(OrderAmendments amendments, QuoteRepository quotes, QuoteSearch search) {
        this.amendments = amendments;
        this.quotes = quotes;
        this.search = search;
    }

    /**
     * A supplement applied to the order.
     *
     * @param contractRevision the contract's revision it reopened or redrew; null when the order had no contract
     */
    public record Amendment(UUID supplementQuoteId, String supplementNumber, Instant appliedAt, BigDecimal totalBefore,
                            BigDecimal totalAfter, Integer contractRevision) {
    }

    /**
     * The order's supplementary quote still open; nothing is sent or signed while it is (§6.5).
     *
     * @param visibleToCustomer whether it was sent to the customer
     */
    public record OpenSupplement(UUID quoteId, String quoteNumber, String status, boolean visibleToCustomer) {
    }

    /** The supplements applied to the order, oldest first. */
    public List<Amendment> amendments(UUID orderId) {
        return amendments.of(orderId).stream().map(a -> new Amendment(a.supplementQuoteId(), a.quoteNumber(),
                a.appliedAt(), a.totalBefore(), a.totalAfter(), a.contractRevision())).toList();
    }

    /** The open supplement, for the staff; for the customer only once sent. Null when none. */
    public OpenSupplement open(UUID orderId, boolean forCustomer) {
        return quotes.liveSupplementOf(orderId).flatMap(search::findRow)
                .map(row -> new OpenSupplement(row.id(), row.quoteNumber(), row.status().name(), row.sentAt() != null))
                .filter(open -> !forCustomer || open.visibleToCustomer())
                .orElse(null);
    }
}
