package com.stockflow.design.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.design.internal.controller.dto.DesignReviewRoundResponse;
import com.stockflow.design.internal.controller.dto.DesignRoundApprovalResponse;
import com.stockflow.design.internal.domain.ReviewRoundStatus;
import com.stockflow.design.internal.service.DesignReviewRoundService;
import com.stockflow.design.internal.service.DesignReviewService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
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
 * Projects' review rounds, for the Production Coordinator (kltn-docs 12 §4.10): one item each in the queue - only the
 * rounds Sales forwarded a design of (design-3d-print plan §11.1) - opened with their designs side by side; each design is decided on its own ({@code POST /designs/{id}/reviews}), or all those
 * still waiting approved in turn. Handlers are public so the permission proxy advises them; the resource is declared on
 * {@code DesignController}.
 */
@RestController
@RequestMapping("/api/v1/design-review-rounds")
@Tag(name = "Design review rounds", description = "Designs of a project submitted together, waiting for review")
class DesignReviewRoundController {

    private final DesignReviewRoundService rounds;
    private final DesignWorkflowWebMapper drafts;

    DesignReviewRoundController(DesignReviewRoundService rounds, DesignWorkflowWebMapper drafts) {
        this.rounds = rounds;
        this.drafts = drafts;
    }

    /**
     * A design at the version seen, with the customer's SKU typed for it (kltn-docs 12 §4.5, chốt lại 2026-12-05) and
     * the colours confirmed for it (design-3d-print plan §10.1 V6): {@code colourCount} null for the machine's count,
     * {@code plateCount} null for the derived plates, {@code overLimitReason} exactly when over the method's limit.
     */
    record DesignAtVersion(@NotNull UUID id, @PositiveOrZero long version, @Size(max = 200) String customerSku,
                           @Positive @Max(12) Integer colourCount, @Positive @Max(14) Integer plateCount,
                           @Size(max = 500) String overLimitReason,
                           @Valid DesignReviewController.PlateChoiceRequest plateChoice) {
    }

    /** The round's designs at the versions the Production Coordinator saw (BR-11), each with its SKU. */
    record ApprovalRequest(@NotNull @Size(min = 1, max = 20) List<@Valid @NotNull DesignAtVersion> designs) {
    }

    @GetMapping
    @Operation(summary = "Projects' review rounds, changed last first; status WAITING or DECIDED narrows them, none reads all")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.APPROVE)
    public ApiResponse<PageResponse<DesignReviewRoundResponse>> queue(@RequestParam(defaultValue = "0") int page,
                                                                      @RequestParam(required = false) Integer size,
                                                                      @RequestParam(required = false) ReviewRoundStatus status) {
        return ApiResponse.ok(Pages.toResponse(rounds.queue(status, Pages.of(page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size)).map(this::toResponse)));
    }

    @GetMapping("/{id}")
    @Operation(summary = "A review round with its designs side by side")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.APPROVE)
    public ApiResponse<DesignReviewRoundResponse> get(@PathVariable UUID id) {
        return ApiResponse.ok(toResponse(rounds.get(id)));
    }

    /** "Duyệt tất cả": each design still waiting approved in turn; one that cannot be stays waiting (BR-20). */
    @PostMapping("/{id}/approvals")
    @Operation(summary = "Approve every design of the round still waiting, one after the other")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.APPROVE)
    public ApiResponse<DesignRoundApprovalResponse> approveAll(@PathVariable UUID id,
            @Valid @RequestBody ApprovalRequest request, @AuthenticatedUser CurrentUser user) {
        var outcomes = rounds.approveAll(id, DesignWorkflowController.actor(user), request.designs().stream()
                .map(d -> new DesignReviewRoundService.ToApprove(d.id(), d.version(), d.customerSku(),
                        new DesignReviewService.Confirmation(d.colourCount(), d.plateCount(), d.overLimitReason(),
                                DesignReviewController.PlateChoiceRequest.toPlates(d.plateChoice()))))
                .toList());
        return ApiResponse.ok(new DesignRoundApprovalResponse(outcomes.stream()
                .map(o -> new DesignRoundApprovalResponse.Outcome(o.designId(), o.outcome(), o.errorCode(),
                        o.message())).toList(), toResponse(rounds.get(id))));
    }

    private DesignReviewRoundResponse toResponse(DesignReviewRoundService.RoundView r) {
        return toResponse(r, drafts);
    }

    /** A round as read, the coordinator's or Sales'. */
    static DesignReviewRoundResponse toResponse(DesignReviewRoundService.RoundView r, DesignWorkflowWebMapper drafts) {
        return new DesignReviewRoundResponse(r.id(), r.projectId(), r.projectName(), r.customerId(), r.customerName(),
                r.submittedBy(), r.submittedAt(), r.closedAt(), r.designs().stream()
                .map(d -> new DesignReviewRoundResponse.Design(d.designId(),
                        d.design() == null ? null : drafts.toResponse(d.design()), d.outcome(), d.decidedAt(),
                        d.salesOutcome(), d.salesDecidedAt(), d.salesDecidedBy(), d.roundState()))
                .toList(), r.imageRightsTerms());
    }
}
