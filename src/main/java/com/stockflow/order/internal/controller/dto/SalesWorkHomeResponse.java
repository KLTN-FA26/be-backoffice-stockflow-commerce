package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The Sales work home's facts beside the per-row counts (quote follow-up A4), always over the customers the caller
 * looks after today.
 */
@Schema(name = "SalesWorkHome")
public record SalesWorkHomeResponse(
        @Schema(description = "When it was read; every age and overdue flag is as of this moment")
        Instant asOf,

        @Schema(description = "The sent quotes the customer has neither accepted nor asked to change, still valid")
        UnansweredQuotes unansweredQuotes,

        @Schema(description = "The caller's customers' pricing requests waiting at routing or costing, the soonest due "
                + "first, at most 50")
        List<PricingRequestWaiting> pricingRequests,

        @Schema(description = "How many pricing requests wait in all; more than pricingRequests holds when truncated")
        long pricingRequestCount,

        @Schema(description = "true: more requests wait than are listed")
        boolean pricingRequestsTruncated,

        @Schema(description = "The home rows whose waiting-since is cheap to read, every key present, in a fixed order")
        List<Queue> queues
) {

    @Schema(name = "SalesWorkHomeUnansweredQuotes")
    public record UnansweredQuotes(
            @Schema(description = "How many wait for the customer's answer", example = "4") long count,
            @Schema(description = "The oldest sending among them; null when none waits") Instant oldestSentAt,
            @Schema(description = "Whole days since oldestSentAt; null when none waits", example = "5")
            Long oldestAgeDays,
            @Schema(description = "After how many days unanswered Sales are told (stockflow.order.quote-follow-up"
                    + ".unanswered-after)", example = "3") long followUpAfterDays,
            @Schema(description = "How many have waited at least followUpAfterDays", example = "2") long pastFollowUp,
            @Schema(description = "How many have waited at least twice that (the Sales Managers were told too)",
                    example = "1") long pastSecondFollowUp) {
    }

    @Schema(name = "SalesWorkHomePricingRequest")
    public record PricingRequestWaiting(
            UUID pricingRequestId,
            @Schema(example = "YCG-261221-0004") String requestNumber,
            @Schema(example = "1") int revisionNo,
            UUID customerId,
            String customerName,
            String customerCode,
            @Schema(description = "ROUTING (the coordinator chooses the warehouse and producers) or COSTING (the "
                    + "Accountant enters the costs)") String step,
            @Schema(description = "Code of the role that holds the step: the production coordinator's for ROUTING, "
                    + "the accountant's for COSTING") String holderRole,
            @Schema(description = "Always null today: a step is held by a role, not assigned to a person")
            UUID assigneeUserId,
            @Schema(description = "Always null today, as assigneeUserId") String assigneeName,
            @Schema(description = "When the step began: Sales' confirmation for ROUTING, the routing for COSTING")
            Instant waitingSince,
            @Schema(description = "When the step is due (working hours of the policy)") Instant dueAt,
            @Schema(description = "true once dueAt has passed") boolean overdue) {
    }

    @Schema(name = "SalesWorkHomeQueue")
    public record Queue(
            @Schema(description = "The home row's key: quote-changes-requested, quote-accepted, "
                    + "contract-awaiting-customer, contract-awaiting-company, cancellations-pending, "
                    + "deliveries-to-decide, shortfalls-to-choose") String key,
            @Schema(description = "Items in it, by the stored status the row's list filters on") long count,
            @Schema(description = "When the item waiting longest started waiting; null when empty")
            Instant oldestSince) {
    }
}
