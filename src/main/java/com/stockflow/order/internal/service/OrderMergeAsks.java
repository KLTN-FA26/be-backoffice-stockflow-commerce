package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.design.api.QuoteRequests;
import com.stockflow.order.internal.repository.QuoteSearch;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Owner decision 2026-12-04 (audit Q3): the customer's merge asks still waiting on the quote an order was converted from
 * (its base quote). Such an ask goes into the order's supplementary quote once Sales merge it (flow audit 2026-12-03
 * §6.3), so a contract sent or signed meanwhile would bind an order the customer has just asked to change: the contract is
 * not sent (nor approved by accounting, which sends it), not e-signed by the customer and no paper signature is recorded
 * while one waits. Sales add the goods (absorb) or decline the ask first.
 *
 * <p>The design module's asks are read lazily, as {@link QuoteService} reads them: the design module reads this one's
 * deals in turn.</p>
 */
@Component
class OrderMergeAsks {

    /**
     * The asks waiting on the order's base quote.
     *
     * @param count how many (one per quote at most today, counted all the same)
     */
    record Waiting(UUID quoteId, String quoteNumber, int count) {
    }

    private final QuoteSearch search;
    private final ObjectProvider<QuoteRequests> requests;

    OrderMergeAsks(QuoteSearch search, ObjectProvider<QuoteRequests> requests) {
        this.search = search;
        this.requests = requests;
    }

    /** The asks waiting on the base quote of {@code orderId}; empty for none, and for an order no quote became. */
    Optional<Waiting> waitingOn(UUID orderId) {
        QuoteRequests source = requests.getIfAvailable();
        if (source == null || orderId == null) {
            return Optional.empty();
        }
        return search.quoteConvertedInto(orderId).flatMap(baseId -> {
            int count = source.pendingMergeAsks(List.of(baseId)).size();
            if (count == 0) {
                return Optional.empty();
            }
            String number = search.findRow(baseId).map(QuoteSearch.Row::quoteNumber).orElse(null);
            return Optional.of(new Waiting(baseId, number, count));
        });
    }

    /**
     * @param customer the refusal is to the customer signing on the portal: its message tells them the company answers
     *                 their ask first, where Sales' tells them to add the goods or decline the ask
     * @throws BusinessException 409 {@code CONTRACT_MERGE_ASK_PENDING}, {@code details.count} and
     *         {@code details.quoteNumber}
     */
    void requireNoneWaiting(UUID orderId, String orderNumber, boolean customer) {
        refusal(orderId, orderNumber, customer).ifPresent(refusal -> {
            throw refusal;
        });
    }

    /** What {@link #requireNoneWaiting} throws, not thrown: the contract's send readiness lists it (plan 2, A). */
    Optional<BusinessException> refusal(UUID orderId, String orderNumber, boolean customer) {
        return waitingOn(orderId).map(waiting -> new BusinessException(ErrorCode.CONTRACT_MERGE_ASK_PENDING, ("Order "
                + "%s: %d merge ask(s) of the customer wait on quote %s; add the goods or decline the ask before the "
                + "contract is sent or signed").formatted(orderNumber, waiting.count(), waiting.quoteNumber()),
                List.of(), Map.of("count", waiting.count(), "quoteNumber", String.valueOf(waiting.quoteNumber())),
                customer ? "refusal.contract.mergeAskPendingCustomer" : "refusal.contract.mergeAskPending",
                waiting.quoteNumber()));
    }
}
