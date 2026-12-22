package com.stockflow.order.internal.service;

import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.order.internal.domain.QuoteFollowUpTimes;
import com.stockflow.order.internal.domain.SalesWorkQueues;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The Sales work home's facts the per-row counts cannot give (quote follow-up A4): how long the oldest item of a queue
 * has waited, the sent quotes nobody answered, and where each pricing request of theirs is stuck and with whom.
 *
 * <p>Always about the customers the caller looks after today - the owner or the cover ({@link SalesReach}), the
 * home's "responsibleToMe" - never every customer, whatever the caller's role: a manager who owns no customer reads
 * an empty home, as the rows' lists would show them. A portal customer is refused. Reads only, a fixed handful of
 * statements whatever the size of the book.</p>
 */
@Service
public class SalesWorkHomeService {

    /** The requests listed one by one; the rest are counted. A salesperson rarely has more than a few waiting. */
    static final int REQUEST_LIMIT = 50;

    private final SalesWorkQueues queues;
    private final SalesReach reach;
    private final CustomerService customers;
    private final QuoteFollowUpTimes times;
    private final Clock clock;

    SalesWorkHomeService(SalesWorkQueues queues, SalesReach reach, CustomerService customers, QuoteFollowUpTimes times,
                         Clock clock) {
        this.queues = queues;
        this.reach = reach;
        this.customers = customers;
        this.times = times;
        this.clock = clock;
    }

    /** Who holds a pricing request's step. */
    public enum Holder { PRODUCTION_COORDINATOR, ACCOUNTANT }

    /** The step a pricing request waits in, named as the pricing request's own steps are. */
    public enum Step { ROUTING, COSTING }

    /**
     * The sent quotes still waiting for the customer's answer.
     *
     * @param oldestSentAt     the oldest sending; null when none waits
     * @param oldestAgeDays    whole days since then; null when none waits
     * @param followUpAfterDays the line after which Sales are told (A3), in days
     * @param pastFollowUp     how many are past that line
     * @param pastSecondFollowUp how many are past twice that line (the Sales Managers were told too)
     */
    public record UnansweredQuotes(long count, Instant oldestSentAt, Long oldestAgeDays, long followUpAfterDays,
                                   long pastFollowUp, long pastSecondFollowUp) {
    }

    /**
     * A pricing request of the caller's customers waiting inside.
     *
     * @param assigneeUserId always null today: a step is held by a role, not assigned to a person
     */
    public record WaitingRequest(UUID pricingRequestId, String requestNumber, int revisionNo, UUID customerId,
                                 String customerName, String customerCode, Step step, Holder holderRole,
                                 UUID assigneeUserId, String assigneeName, Instant waitingSince, Instant dueAt,
                                 boolean overdue) {
    }

    /**
     * One of the home's existing rows.
     *
     * @param oldestSince when the item waiting longest started waiting; null when the row is empty
     */
    public record Queue(String key, long count, Instant oldestSince) {
    }

    /** What the home reads, as of {@code asOf}. */
    public record WorkHome(Instant asOf, UnansweredQuotes unansweredQuotes, List<WaitingRequest> pricingRequests,
                           long pricingRequestCount, boolean pricingRequestsTruncated, List<Queue> queues) {
    }

    @Transactional(readOnly = true)
    public WorkHome of(CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        Instant now = clock.instant();
        long followUpDays = times.unansweredAfter().toDays();
        Set<UUID> mine = reach.reachOf(user.userId(), null).responsible();
        if (mine.isEmpty()) {
            return new WorkHome(now, new UnansweredQuotes(0, null, null, followUpDays, 0, 0), List.of(), 0, false,
                    queues(SalesWorkQueues.emptyQueues()));
        }
        SalesWorkQueues.SentQuotes sent = queues.unansweredQuotes(mine, now, times.firstFollowUpSentBy(now),
                times.secondFollowUpSentBy(now));
        UnansweredQuotes unanswered = new UnansweredQuotes(sent.count(), sent.oldestSentAt(),
                sent.oldestSentAt() == null ? null : Duration.between(sent.oldestSentAt(), now).toDays(),
                followUpDays, sent.pastFirstLine(), sent.pastSecondLine());
        List<SalesWorkQueues.WaitingRequest> waiting = queues.waitingPricingRequests(mine, REQUEST_LIMIT);
        long requestCount = waiting.size() < REQUEST_LIMIT ? waiting.size() : queues.waitingPricingRequestCount(mine);
        Map<UUID, CustomerLabel> labels = waiting.isEmpty() ? Map.of()
                : customers.labels(waiting.stream().map(SalesWorkQueues.WaitingRequest::customerId).distinct()
                        .toList());
        List<WaitingRequest> requests = waiting.stream().map(r -> request(r, labels.get(r.customerId()), now))
                .toList();
        return new WorkHome(now, unanswered, requests, requestCount, requestCount > requests.size(),
                queues(queues.queues(mine)));
    }

    private static List<Queue> queues(List<SalesWorkQueues.Queue> found) {
        return found.stream().map(q -> new Queue(q.key(), q.count(), q.oldestSince())).toList();
    }

    private static WaitingRequest request(SalesWorkQueues.WaitingRequest r, CustomerLabel label, Instant now) {
        boolean routing = "AWAITING_ROUTE".equals(r.status());
        return new WaitingRequest(r.id(), r.requestNumber(), r.revisionNo(), r.customerId(),
                label == null ? null : label.name(), label == null ? null : label.code(),
                routing ? Step.ROUTING : Step.COSTING, routing ? Holder.PRODUCTION_COORDINATOR : Holder.ACCOUNTANT,
                null, null, r.waitingSince(), r.dueAt(), r.dueAt() != null && !now.isBefore(r.dueAt()));
    }
}
