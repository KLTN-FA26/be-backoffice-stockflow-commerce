package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The progress of a customer's quote request (B4.1; THIET-KE k.6): the staff version with seven steps and the name of
 * the Sales who hold theirs, and the customer's shorter version with five steps and no name. Neither carries a cost,
 * a floor or a margin.
 */
public final class QuoteRequestProgressResponse {

    private QuoteRequestProgressResponse() {
    }

    @Schema(description = "Back office: where the quote request stands, who holds each step and since when")
    public record Staff(UUID requestId,
                        @Schema(description = "OPEN or CLOSED") String requestStatus,
                        @Schema(description = "The quote that answers it (drawn from it, or the one a merge ask "
                                + "joined); null before") UUID quoteId,
                        String quoteNumber,
                        @Schema(description = "As Sales see it: a sent quote past its validity is EXPIRED")
                        String quoteStatus,
                        List<StaffStep> steps,
                        @Schema(description = "The pricing request Sales confirmed from it (its newest live "
                                + "revision); null before") UUID pricingRequestId,
                        String pricingRequestNumber) {
    }

    @Schema(description = "One step")
    public record StaffStep(
            @Schema(description = "SALES_REVIEW, TECHNICAL_REVIEW, SALES_CONFIRM, ROUTING, COSTING, DRAFTING, "
                    + "PRICE_REVIEW, SENT, CUSTOMER_ANSWER") String key,
            @Schema(description = "DONE, CURRENT, TODO, or SKIPPED (a price review that was not needed)") String state,
            StaffHolder holder,
            @Schema(description = "Since when the holder holds it; only on a CURRENT step") Instant since,
            @Schema(description = "Past its deadline: the pricing request's route or cost due time, the price "
                    + "review's, the quote's validity") boolean overdue,
            @Schema(description = "Designs past this step, on the two design steps; null otherwise") Integer done,
            @Schema(description = "Designs on the request, on the same steps; null otherwise") Integer total,
            @Schema(description = "The customer's answer: ACCEPTED or CHANGES_REQUESTED; null before") String outcome) {
    }

    @Schema(description = "Who holds a step")
    public record StaffHolder(
            @Schema(description = "SALES, PRODUCTION_COORDINATOR, ACCOUNTANT, SALES_MANAGER or CUSTOMER (on the "
                    + "design step: a design is back with the customer)") String role,
            @Schema(description = "The customer's salesperson, on a Sales step; null otherwise or with none")
            String userName) {
    }

    @Schema(description = "Portal: where my quote request stands")
    public record Customer(UUID requestId,
                           @Schema(description = "OPEN or CLOSED") String requestStatus,
                           @Schema(description = "The quote, once I have been sent it; null before") UUID quoteId,
                           String quoteNumber,
                           String quoteStatus,
                           List<CustomerStep> steps,
                           @Schema(description = "Always null on the customer's copy") UUID pricingRequestId,
                           @Schema(description = "Always null on the customer's copy") String pricingRequestNumber) {
    }

    @Schema(description = "One step of the customer's version")
    public record CustomerStep(
            @Schema(description = "SALES_REVIEW, TECHNICAL_REVIEW, PREPARING_QUOTE, SENT, CUSTOMER_ANSWER")
            String key,
            @Schema(description = "DONE, CURRENT or TODO") String state,
            CustomerHolder holder,
            @Schema(description = "On PREPARING_QUOTE while CURRENT: CONFIRMING (\"Đang chốt yêu cầu\"), PRICING "
                    + "(\"Đang tính giá\") or DRAFTING (\"Đang soạn báo giá\"); null otherwise") String phase,
            @Schema(description = "Since when; only on a CURRENT step") Instant since,
            boolean overdue,
            Integer done,
            Integer total,
            @Schema(description = "My answer: ACCEPTED or CHANGES_REQUESTED; null before") String outcome) {
    }

    @Schema(description = "Who holds a step, by role only")
    public record CustomerHolder(@Schema(description = "SALES, PRODUCTION_COORDINATOR or CUSTOMER") String role) {
    }
}
