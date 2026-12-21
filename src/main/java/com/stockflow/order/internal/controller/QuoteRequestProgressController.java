package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.order.internal.controller.dto.QuoteRequestProgressResponse;
import com.stockflow.order.internal.domain.QuoteRequestProgress;
import com.stockflow.order.internal.service.QuoteRequestProgressService;
import com.stockflow.order.internal.service.QuoteRequestProgressService.CustomerProgress;
import com.stockflow.order.internal.service.QuoteRequestProgressService.StaffProgress;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * The progress of a customer's quote request (B4.1; KE-HOACH 8.1; THIET-KE k.6). The path is the design module's
 * request, the endpoint this module's, because the steps after the designs - costing, drafting, the price review,
 * sending, the answer - are quotes', as {@link QuoteFromRequestController}'s is.
 *
 * <p>{@code sales-quotes:READ}, which the portal customer holds too: the back-office endpoint refuses a customer
 * (403) and checks the reader acts for the request's customer; the {@code /mine} endpoint answers only a customer and
 * only about their own requests (404 for another's).</p>
 */
@RestController
@RequestMapping("/api/v1")
@Tag(name = "Quotes")
class QuoteRequestProgressController {

    private final QuoteRequestProgressService progress;

    QuoteRequestProgressController(QuoteRequestProgressService progress) {
        this.progress = progress;
    }

    @GetMapping("/design-project-quote-requests/{requestId}/progress")
    @Operation(summary = "Where a quote request stands: nine steps (designs, Sales' confirmation, route, costs, "
            + "drafting, price review, sent, answer), who holds each (the salesperson by name), since when, overdue, "
            + "\"done/total\" designs on the design steps, and the pricing request confirmed from it. 403 for a portal customer; "
            + "404 no such request; 409 CUSTOMER_OWNED_BY_OTHER_SALES for a customer the reader does not act for")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.READ)
    public ApiResponse<QuoteRequestProgressResponse.Staff> staff(@PathVariable UUID requestId,
                                                                 @AuthenticatedUser CurrentUser user) {
        StaffProgress found = progress.forStaff(user, requestId);
        return ApiResponse.ok(new QuoteRequestProgressResponse.Staff(found.requestId(), found.requestStatus(),
                found.quoteId(), found.quoteNumber(), found.quoteStatus(), found.steps().stream()
                .map(s -> staffStep(s.step(), s.holderUserName())).toList(), found.pricingRequestId(),
                found.pricingRequestNumber()));
    }

    @GetMapping("/design-project-quote-requests/mine/{requestId}/progress")
    @Operation(summary = "Portal: where my quote request stands, in five steps (confirming, pricing and drafting the "
            + "quote are one step, PREPARING_QUOTE). 403 for a staff reader; 404 for no such request or another customer's")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.READ)
    public ApiResponse<QuoteRequestProgressResponse.Customer> mine(@PathVariable UUID requestId,
                                                                   @AuthenticatedUser CurrentUser user) {
        CustomerProgress found = progress.forCustomer(user, requestId);
        return ApiResponse.ok(new QuoteRequestProgressResponse.Customer(found.requestId(), found.requestStatus(),
                found.quoteId(), found.quoteNumber(), found.quoteStatus(), found.steps().stream()
                .map(QuoteRequestProgressController::customerStep).toList(), null, null));
    }

    private static QuoteRequestProgressResponse.StaffStep staffStep(QuoteRequestProgress.Step step, String userName) {
        return new QuoteRequestProgressResponse.StaffStep(step.key().name(), step.state().name(),
                new QuoteRequestProgressResponse.StaffHolder(step.holder().name(), userName), step.since(),
                step.overdue(), step.done(), step.total(), step.outcome() == null ? null : step.outcome().name());
    }

    private static QuoteRequestProgressResponse.CustomerStep customerStep(QuoteRequestProgress.CustomerStep step) {
        return new QuoteRequestProgressResponse.CustomerStep(step.key().name(), step.state().name(),
                new QuoteRequestProgressResponse.CustomerHolder(step.holder().name()),
                step.phase() == null ? null : step.phase().name(), step.since(), step.overdue(), step.done(),
                step.total(), step.outcome() == null ? null : step.outcome().name());
    }
}
