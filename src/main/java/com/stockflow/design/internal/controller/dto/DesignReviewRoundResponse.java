package com.stockflow.design.internal.controller.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A project's review round as the coordinator or Sales read it (kltn-docs 12 §4.10; design-3d-print plan §11): the
 * project's name as context and nothing else of it (BR-17), the customer, and each design with the Sales step's outcome
 * and the decision on it - {@code outcome} absent while it waits. {@code closedAt} is set once every design is decided
 * (BR-20). {@code imageRightsTerms} names the wording of the commitment the customer agreed to when submitting the
 * round (task 3.6) - by {@code submittedBy} at {@code submittedAt}.
 */
public record DesignReviewRoundResponse(UUID id, UUID projectId, String projectName, UUID customerId,
                                        String customerName, UUID submittedBy, Instant submittedAt, Instant closedAt,
                                        List<Design> designs, String imageRightsTerms) {

    /**
     * One design of the round, Sales' outcome ({@code FORWARDED}, {@code RETURNED}; absent while it waits for Sales)
     * and the decision on it ({@code APPROVED}, {@code RETURNED} - at either step; {@code WITHDRAWN} by the customer
     * before Sales decided, with no Sales outcome). {@code roundState} is where the design stands in this round
     * ({@code SALES_REVIEW}, {@code PENDING_REVIEW}, {@code APPROVED}, {@code RETURNED}, {@code WITHDRAWN}),
     * from the round's own row - show it, not {@code design.status}, which is the design today and may belong to a
     * later round. {@code design} - the design as it is now - only to whom it waits for or once approved in this round:
     * returned or withdrawn here, or deleted, it is its owner's alone (kltn-docs 12 BR-03).
     */
    public record Design(UUID designId, DesignDraftResponse design, String outcome, Instant decidedAt,
                         String salesOutcome, Instant salesDecidedAt, UUID salesDecidedBy, String roundState) {
    }
}
