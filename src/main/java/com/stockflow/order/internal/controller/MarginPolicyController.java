package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.controller.dto.CostSheetRequests;
import com.stockflow.order.internal.domain.MarginLayer;
import com.stockflow.order.internal.domain.MarginPair;
import com.stockflow.order.internal.service.CostSheetService.SheetView;
import com.stockflow.order.internal.service.MarginPolicyService;
import com.stockflow.order.internal.service.MarginPolicyService.ChangeView;
import com.stockflow.order.internal.service.MarginPolicyService.ImpactView;
import com.stockflow.order.internal.service.MarginPolicyService.PolicyView;
import com.stockflow.order.internal.service.MarginPolicyService.ProductTypeView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The margin policy (ADR-0021; THIET-KE k.1b): the company's pair and the cost flow's settings, a pair per print product
 * type, a band per cost sheet in force, their history and the preview of a change. Read as the cost sheets are; changed
 * by the Sales Manager and the administrator. Staff only.
 */
@RestController
@Tag(name = "Margin policy", description = "Markup pairs by layer, their history and the impact of a change")
@PermissionResource(
        code = OrderResources.MARGIN_POLICIES,
        group = "Sales",
        label = "Margin policy",
        route = "/admin/margin-policy",
        apiPath = "/api/v1/pricing-settings/margins",
        actions = {Action.VIEW_PAGE, Action.READ, Action.UPDATE})
class MarginPolicyController {

    private static final String BASE = "/api/v1/pricing-settings/margins";

    private final MarginPolicyService policy;

    MarginPolicyController(MarginPolicyService policy) {
        this.policy = policy;
    }

    @GetMapping(BASE)
    @Operation(summary = "The company's pair and settings, and every print product type with its pair or none")
    @RequiresPermission(resource = OrderResources.MARGIN_POLICIES, action = Action.READ)
    public ApiResponse<PolicyView> view(@AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(policy.view());
    }

    @PutMapping(BASE + "/default")
    @Operation(summary = "Save the company's pair and settings; one history row per field moved. 400 "
            + "MARGIN_POLICY_INVALID, 409 OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.MARGIN_POLICIES, action = Action.UPDATE)
    public ApiResponse<PolicyView> updateDefault(@Valid @RequestBody CostSheetRequests.DefaultUpdate request,
                                                 @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(policy.updateDefault(new MarginPolicyService.UpdateDefaultCommand(request.version(),
                request.minMarkupPercent(), request.targetMarkupPercent(), request.suggestedPriceStep(),
                request.costValidityDays(), request.costExpiryNoticeDays(), request.costDigestTime(),
                request.costRequestDueHours(), request.priceReviewDueHours(), request.note()), user.userId()));
    }

    @PutMapping(BASE + "/product-types/{typeId}")
    @Operation(summary = "Give a print product type its pair (no version) or change it. 400 MARGIN_POLICY_INVALID, "
            + "404 PRINT_PRODUCT_TYPE_NOT_FOUND, 409 OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.MARGIN_POLICIES, action = Action.UPDATE)
    public ApiResponse<ProductTypeView> putProductType(@PathVariable UUID typeId,
                                                       @Valid @RequestBody CostSheetRequests.ProductTypePair request,
                                                       @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(policy.putProductType(typeId, request.version(), request.minMarkupPercent(),
                request.targetMarkupPercent(), request.note(), user.userId()));
    }

    @DeleteMapping(BASE + "/product-types/{typeId}")
    @Operation(summary = "Remove a type's pair: it follows the company's again. 404 PRINT_PRODUCT_TYPE_NOT_FOUND, 409 "
            + "OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.MARGIN_POLICIES, action = Action.UPDATE)
    public ResponseEntity<Void> deleteProductType(@PathVariable UUID typeId, @RequestParam long version,
                                                  @RequestParam(required = false) String note,
                                                  @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        policy.deleteProductType(typeId, version, note, user.userId());
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/api/v1/cost-sheets/{id}/margin-override")
    @Operation(summary = "Give a cost sheet in force a band of its own (no version) or change it, with a reason; "
            + "keptFromOverrideId copies the band of the sheet it replaced. 400 MARGIN_POLICY_INVALID, "
            + "MARGIN_OVERRIDE_REASON_REQUIRED; 404 COST_SHEET_NOT_FOUND; 409 COST_SHEET_SUPERSEDED, OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.MARGIN_POLICIES, action = Action.UPDATE)
    public ApiResponse<SheetView> putOverride(@PathVariable UUID id,
                                              @Valid @RequestBody CostSheetRequests.Override request,
                                              @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(policy.putOverride(id, new MarginPolicyService.PutOverrideCommand(request.version(),
                request.minMarkupPercent(), request.targetMarkupPercent(), pairs(request.breaks()), request.reason(),
                request.keptFromOverrideId()), user.userId()));
    }

    @DeleteMapping("/api/v1/cost-sheets/{id}/margin-override")
    @Operation(summary = "Remove a sheet's band, saying why: its breaks follow the type's pair or the company's again. "
            + "400 MARGIN_OVERRIDE_REASON_REQUIRED; 404 COST_SHEET_NOT_FOUND; 409 COST_SHEET_SUPERSEDED, "
            + "OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.MARGIN_POLICIES, action = Action.UPDATE)
    public ApiResponse<SheetView> deleteOverride(@PathVariable UUID id, @RequestParam long version,
                                                 @RequestParam(required = false) String note,
                                                 @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(policy.deleteOverride(id, version, note, user.userId()));
    }

    @PostMapping(BASE + "/impact")
    @Operation(summary = "What a change of one layer would do to the DRAFT quotes not sent for review: counts and up to "
            + "50 quotes with the tiers it moves. Writes nothing, locks nothing")
    @RequiresPermission(resource = OrderResources.MARGIN_POLICIES, action = Action.UPDATE)
    public ApiResponse<ImpactView> impact(@Valid @RequestBody CostSheetRequests.Impact request,
                                          @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(policy.impact(new MarginPolicyService.ImpactCommand(layer(request.layer()),
                request.key(), request.minMarkupPercent(), request.targetMarkupPercent(), pairs(request.breaks()),
                request.suggestedPriceStep()), user.userId()));
    }

    @GetMapping(BASE + "/changes")
    @Operation(summary = "The history of the margin policy, newest first; layer, from and to optional")
    @RequiresPermission(resource = OrderResources.MARGIN_POLICIES, action = Action.READ)
    public ApiResponse<PageResponse<ChangeView>> changes(
            @RequestParam(required = false) MarginLayer layer,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + Pages.DEFAULT_PAGE_SIZE) int size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(Pages.toResponse(policy.changes(layer, from, to, Pages.of(page, size))));
    }

    private static MarginLayer layer(String layer) {
        try {
            return MarginLayer.valueOf(layer.strip());
        } catch (IllegalArgumentException unknown) {
            throw new BusinessException(ErrorCode.MARGIN_POLICY_INVALID, "Unknown layer " + layer);
        }
    }

    /** The pairs per break by carton count; a break named twice is refused. */
    private static Map<Integer, MarginPair> pairs(List<CostSheetRequests.BreakPair> breaks) {
        Map<Integer, MarginPair> pairs = new LinkedHashMap<>();
        if (breaks == null) {
            return pairs;
        }
        for (CostSheetRequests.BreakPair pair : breaks) {
            if (pair == null || pair.minCartons() == null || pairs.containsKey(pair.minCartons())) {
                throw new BusinessException(ErrorCode.MARGIN_POLICY_INVALID,
                        "Each pair per break names a different break");
            }
            pairs.put(pair.minCartons(), new MarginPair(pair.min(), pair.target()));
        }
        return pairs;
    }
}
