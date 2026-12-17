package com.stockflow.design.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.design.internal.controller.dto.DesignDraftResponse;
import com.stockflow.design.internal.service.DesignReturns;
import com.stockflow.design.internal.service.DesignReviewService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import com.stockflow.design.spi.PlateSets;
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
 * The Production Coordinator's review of customers' designs (kltn-docs 12 §4.4; the Sales Manager's until
 * V20261213000200 moved {@code design-designs:APPROVE}). Handlers are public so the permission proxy advises them; the
 * resource is declared once, on {@code DesignController}.
 */
@RestController
@RequestMapping("/api/v1/designs")
@Tag(name = "Design review", description = "Customers' designs waiting for the Production Coordinator")
class DesignReviewController {

    private final DesignReviewService reviews;
    private final DesignWorkflowWebMapper mapper;

    DesignReviewController(DesignReviewService reviews, DesignWorkflowWebMapper mapper) {
        this.reviews = reviews;
        this.mapper = mapper;
    }

    /**
     * {@code notes} is required when returning (the reason, BR-06), optional when approving. {@code customerSku} is
     * required when approving: the customer's SKU the reviewer typed (kltn-docs 12 §4.5, chốt lại 2026-12-05).
     *
     * <p>Approving (design-3d-print plan §10.1 V6): {@code colourCount} the colours confirmed, null for the machine's
     * count and never fewer; {@code plateCount} the plates, null for those colours plus what the method's white rules
     * add; {@code overLimitReason} required exactly when the colours exceed the method's limit under a {@code REVIEW}
     * rule. Returning: {@code issues} the things to fix, and {@code suggestedPrintMethodCode} with
     * {@code suggestedPrintLayout}, another method offered on the design's template. Each is ignored by the other
     * decision.</p>
     */
    record DecisionRequest(@PositiveOrZero long version, @NotNull Boolean approved, @Size(max = 2000) String notes,
                           @Size(max = 200) String customerSku, @Positive @Max(12) Integer colourCount,
                           @Positive @Max(14) Integer plateCount, @Size(max = 500) String overLimitReason,
                           @Size(max = 50) List<@Valid @NotNull IssueRequest> issues,
                           @Size(max = 50) String suggestedPrintMethodCode, @Size(max = 20) String suggestedPrintLayout,
                           @Valid PlateChoiceRequest plateChoice) {
    }

    /**
     * The plates of an approved design (KE-HOACH 3.11.3): NEW, REUSE_PARENT, PARTIAL or PER_RUN, the cost of what is
     * made (whole dong above 0; none for REUSE_PARENT) and, for PARTIAL, how many plates are made again.
     */
    record PlateChoiceRequest(@NotNull PlateSets.Choice kind, java.math.BigDecimal cost,
                              @Positive @Max(14) Integer plateCount) {

        static DesignReviewService.Plates toPlates(PlateChoiceRequest request) {
            return request == null ? null
                    : new DesignReviewService.Plates(request.kind(), request.cost(), request.plateCount());
        }
    }

    /**
     * One thing to fix on a returned design: the rule broken ({@code COLOR_COUNT_EXCEEDED}, {@code ON_SEAM},
     * {@code OTHER}, ...), the print area and element it is about - neither for the whole design - and a note.
     */
    record IssueRequest(@NotNull @Size(max = 40) String rule, @Size(max = 50) String surfaceCode,
                        @Size(max = 100) String elementId, @Size(max = 500) String note) {

        DesignReturns.Issue toIssue() {
            return new DesignReturns.Issue(rule, surfaceCode, elementId, note);
        }
    }

    /** What a return says, as {@link DesignReturns} checks it. */
    static DesignReturns.Note note(String notes, List<IssueRequest> issues, String method, String layout) {
        return new DesignReturns.Note(notes, issues == null ? List.of()
                : issues.stream().map(IssueRequest::toIssue).toList(), method, layout);
    }

    /**
     * What may be chosen for the plates of a design waiting for review: the method's plate reuse, the parent SKU's set
     * of a revision, and each choice offered or refused with its reason. Read without a lock; the approval checks
     * again. 404 for a design not waiting.
     */
    @GetMapping("/{id}/plate-options")
    @Operation(summary = "Plate choices for a design waiting for review")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.APPROVE)
    public ApiResponse<PlateSets.Options> plateOptions(@PathVariable UUID id) {
        return ApiResponse.ok(reviews.plateOptions(id));
    }

    /** The customer's SKU as an approval would store it, still free when read. */
    record CustomerSkuCheckResponse(String sku) {
    }

    /**
     * Approves the design - its files stamped and frozen with the layout, the colours and plates confirmed in a
     * snapshot and the customer's SKU issued, in one step (BR-09) - or returns it with a reason, the issues and perhaps a
     * suggested print method. Either way at the version reviewed (BR-11). Only a design Sales forwarded waits here.
     */
    @PostMapping("/{id}/reviews")
    @Operation(summary = "Approve or return a design waiting for review")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.APPROVE)
    public ApiResponse<DesignDraftResponse> decide(@PathVariable UUID id, @Valid @RequestBody DecisionRequest request,
                                                   @AuthenticatedUser CurrentUser user) {
        UUID actor = DesignWorkflowController.actor(user);
        if (Boolean.TRUE.equals(request.approved())) {
            return ApiResponse.ok(mapper.toResponse(reviews.approve(id, actor, request.version(), request.notes(),
                    request.customerSku(), new DesignReviewService.Confirmation(request.colourCount(),
                            request.plateCount(), request.overLimitReason(),
                            PlateChoiceRequest.toPlates(request.plateChoice())))));
        }
        return ApiResponse.ok(mapper.toResponse(reviews.returnDesign(id, actor, request.version(),
                note(request.notes(), request.issues(), request.suggestedPrintMethodCode(),
                        request.suggestedPrintLayout()))));
    }

    /**
     * Whether {@code sku} would do as the customer's SKU of a design waiting for review - the source variant's SKU, a
     * hyphen and more, held by no customer's SKU or catalogue variant (12 §4.5) - answered while the reviewer types.
     * Refused as the approval would refuse it: {@code CUSTOMER_SKU_INVALID} (400) or {@code CUSTOMER_SKU_TAKEN} (409).
     * The approval checks again: another reviewer may take the code in between.
     */
    @GetMapping("/{id}/customer-sku-check")
    @Operation(summary = "Check a customer SKU typed for a design waiting for review")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.APPROVE)
    public ApiResponse<CustomerSkuCheckResponse> checkCustomerSku(@PathVariable UUID id, @RequestParam String sku) {
        return ApiResponse.ok(new CustomerSkuCheckResponse(reviews.checkCustomerSku(id, sku)));
    }

    @GetMapping("/review-queue")
    @Operation(summary = "Customers' designs waiting for review, changed last first")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.APPROVE)
    public ApiResponse<PageResponse<DesignDraftResponse>> queue(@RequestParam(defaultValue = "0") int page,
                                                                @RequestParam(required = false) Integer size) {
        return ApiResponse.ok(Pages.toResponse(reviews.queue(Pages.of(page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size)).map(mapper::toResponse)));
    }
}
