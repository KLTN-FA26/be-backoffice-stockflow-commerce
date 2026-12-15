package com.stockflow.design.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.design.internal.controller.dto.DesignDraftResponse;
import com.stockflow.design.internal.controller.dto.DesignReviewRoundResponse;
import com.stockflow.design.internal.domain.ReviewRoundStatus;
import com.stockflow.design.internal.service.DesignSalesReviewService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Sales' step on customers' designs before the Production Coordinator (design-3d-print plan §11): the rounds of the
 * customers the caller looks after - every customer for a Sales Manager - each opened read-only with the coordinator's
 * detail, its designs forwarded to the coordinator or returned to the customer. Handlers are public so the permission
 * proxy advises them.
 */
@RestController
@RequestMapping("/api/v1/design-sales-reviews")
@Tag(name = "Design Sales review", description = "Customers' designs waiting for Sales before the technical review")
@PermissionResource(code = DesignResources.SALES_REVIEWS, group = "Design", label = "Design Sales reviews",
        route = "/design-sales-reviews", apiPath = "/api/v1/design-sales-reviews",
        actions = {Action.VIEW_PAGE, Action.READ, Action.APPROVE})
class DesignSalesReviewController {

    private final DesignSalesReviewService reviews;
    private final DesignWorkflowWebMapper drafts;

    DesignSalesReviewController(DesignSalesReviewService reviews, DesignWorkflowWebMapper drafts) {
        this.reviews = reviews;
        this.drafts = drafts;
    }

    /** A design of the round at the version Sales saw (BR-11). */
    record DesignAtVersion(@NotNull UUID id, @PositiveOrZero long version) {
    }

    /** The designs of the round to forward, each at the version seen. */
    record ForwardRequest(@NotNull @Size(min = 1, max = 20) List<@Valid @NotNull DesignAtVersion> designs) {
    }

    /** What forwarding did to each design, and the round as it is now. */
    record ForwardResponse(List<Outcome> outcomes, DesignReviewRoundResponse round) {

        /** {@code FORWARDED}, or {@code NOT_FORWARDED} / {@code SKIPPED} with the reason. */
        record Outcome(UUID designId, String outcome, String errorCode, String message) {
        }
    }

    /**
     * A design returned by Sales at the version seen: {@code notes} the reason, required; {@code issues} the things to
     * fix; {@code suggestedPrintMethodCode} with {@code suggestedPrintLayout}, another method offered on the design's
     * template, which the customer takes with one click.
     */
    record ReturnRequest(@PositiveOrZero long version, @NotNull @Size(max = 2000) String notes,
                         @Size(max = 50) List<DesignReviewController.@Valid @NotNull IssueRequest> issues,
                         @Size(max = 50) String suggestedPrintMethodCode, @Size(max = 20) String suggestedPrintLayout) {
    }

    @GetMapping
    @Operation(summary = "Review rounds of the caller's customers, changed last first; WAITING or DECIDED narrows them")
    @RequiresPermission(resource = DesignResources.SALES_REVIEWS, action = Action.READ)
    public ApiResponse<PageResponse<DesignReviewRoundResponse>> queue(@RequestParam(defaultValue = "0") int page,
                                                                      @RequestParam(required = false) Integer size,
                                                                      @RequestParam(required = false) ReviewRoundStatus status,
                                                                      @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(Pages.toResponse(reviews.queue(DesignWorkflowController.actor(user), status,
                Pages.of(page, size == null ? Pages.DEFAULT_PAGE_SIZE : size)).map(this::toResponse)));
    }

    @GetMapping("/{id}")
    @Operation(summary = "A review round with its designs side by side, read-only")
    @RequiresPermission(resource = DesignResources.SALES_REVIEWS, action = Action.READ)
    public ApiResponse<DesignReviewRoundResponse> get(@PathVariable UUID id, @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(toResponse(reviews.get(DesignWorkflowController.actor(user), id)));
    }

    /** One or more designs of the round forwarded to the coordinator, each in a step of its own. */
    @PostMapping("/{id}/forwardings")
    @Operation(summary = "Forward designs of the round to the Production Coordinator")
    @RequiresPermission(resource = DesignResources.SALES_REVIEWS, action = Action.APPROVE)
    public ApiResponse<ForwardResponse> forward(@PathVariable UUID id, @Valid @RequestBody ForwardRequest request,
                                                @AuthenticatedUser CurrentUser user) {
        UUID actor = DesignWorkflowController.actor(user);
        var outcomes = reviews.forward(id, actor, request.designs().stream()
                .map(d -> new DesignSalesReviewService.DesignAtVersion(d.id(), d.version())).toList());
        return ApiResponse.ok(new ForwardResponse(outcomes.stream().map(o -> new ForwardResponse.Outcome(
                o.designId(), o.outcome(), o.errorCode(), o.message())).toList(), toResponse(reviews.get(actor, id))));
    }

    /** A design of the round returned to its customer with a note, the issues and perhaps a suggested print method. */
    @PostMapping("/{id}/designs/{designId}/return")
    @Operation(summary = "Return a design of the round to the customer")
    @RequiresPermission(resource = DesignResources.SALES_REVIEWS, action = Action.APPROVE)
    public ApiResponse<DesignDraftResponse> returnDesign(@PathVariable UUID id, @PathVariable UUID designId,
                                                         @Valid @RequestBody ReturnRequest request,
                                                         @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(drafts.toResponse(reviews.returnDesign(id, designId, DesignWorkflowController.actor(user),
                request.version(), DesignReviewController.note(request.notes(), request.issues(),
                        request.suggestedPrintMethodCode(), request.suggestedPrintLayout()))));
    }

    private DesignReviewRoundResponse toResponse(com.stockflow.design.internal.service.DesignReviewRoundService.RoundView r) {
        return DesignReviewRoundController.toResponse(r, drafts);
    }
}
