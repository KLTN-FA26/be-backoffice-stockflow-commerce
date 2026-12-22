package com.stockflow.order.internal.domain;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * What waits for a salesperson, read for their work home (quote follow-up A4): always over the customers they look
 * after today, never every customer. Grouped statements - a count and the oldest moment per queue - never rows per item,
 * except the pricing requests, which are few and shown one by one.
 */
public interface SalesWorkQueues {

    /**
     * The SENT quotes still valid and not answered (A3's predicate).
     *
     * @param oldestSentAt   the oldest sending among them; null when there is none
     * @param pastFirstLine  how many were sent at or before the first follow-up line
     * @param pastSecondLine how many were sent at or before the second (twice the first)
     */
    record SentQuotes(long count, Instant oldestSentAt, long pastFirstLine, long pastSecondLine) { }

    SentQuotes unansweredQuotes(Collection<UUID> customerIds, Instant now, Instant firstLine, Instant secondLine);

    /**
     * A pricing request waiting at routing (the Production Coordinator) or costing (the Accountant).
     *
     * @param status       {@code AWAITING_ROUTE} or {@code AWAITING_COST}
     * @param waitingSince when the step it waits in began: confirmed by Sales for routing, routed for costing
     * @param dueAt        when that step is due
     */
    record WaitingRequest(UUID id, String requestNumber, int revisionNo, UUID customerId, String status,
                          Instant waitingSince, Instant dueAt) { }

    /** The customers' requests waiting in a step, the soonest due first, at most {@code limit}. */
    List<WaitingRequest> waitingPricingRequests(Collection<UUID> customerIds, int limit);

    /** How many of the customers' requests wait in a step. */
    long waitingPricingRequestCount(Collection<UUID> customerIds);

    /**
     * One of the Sales home's existing queues.
     *
     * @param key         the home row's key ({@code quote-changes-requested}, ...)
     * @param oldestSince when the item waiting longest started waiting; null when the queue is empty
     */
    record Queue(String key, long count, Instant oldestSince) { }

    /** Every queue {@link #queues} answers, in the order the home shows them - the home rows' own keys. */
    List<String> QUEUE_KEYS = List.of("quote-changes-requested", "quote-accepted", "contract-awaiting-customer",
            "contract-awaiting-company", "cancellations-pending", "deliveries-to-decide", "shortfalls-to-choose");

    /** The queues whose waiting-since is on their own row, in one statement; every key answered, empty or not. */
    List<Queue> queues(Collection<UUID> customerIds);

    /** Every queue empty: what a caller who looks after no customer reads. */
    static List<Queue> emptyQueues() {
        return QUEUE_KEYS.stream().map(key -> new Queue(key, 0, null)).toList();
    }
}
