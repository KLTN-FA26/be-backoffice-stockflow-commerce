package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.controller.dto.FreightBudgetSettingRequests;
import com.stockflow.order.internal.controller.dto.FreightBudgetSettingResponses.FreightBudgetSettingChangeResponse;
import com.stockflow.order.internal.controller.dto.FreightBudgetSettingResponses.FreightBudgetSettingResponse;
import com.stockflow.order.internal.service.FreightBudgetSettingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The vehicle budget parameters (HOP-DONG-API §3.2 S1-S3): the contingency a quote's budget adds to the price of its
 * vehicles (VC-4) and the threshold over a trip's budget from which a booking waits for the Sales Manager (VC-12).
 * VC-14 separates who keeps them from who uses them: the Sales Manager (and the System Admin) change them, Sales read
 * them; the grants say so, so a matrix edit widens the rule without a code change. Staff only.
 */
@RestController
@Tag(name = "Freight settings", description = "The contingency and the overrun threshold of the vehicle budget")
@PermissionResource(code = OrderResources.FREIGHT_BUDGET_SETTINGS, group = "Sales", label = "Freight budget settings",
        route = "/admin/freight-settings", apiPath = "/api/v1/freight-settings",
        actions = {Action.READ, Action.UPDATE})
class FreightBudgetSettingController {

    private final FreightBudgetSettingService settings;

    FreightBudgetSettingController(FreightBudgetSettingService settings) {
        this.settings = settings;
    }

    @GetMapping("/api/v1/freight-settings/budget")
    @Operation(summary = "S1: the contingency (VC-4) and the overrun threshold (VC-12) in force, with their version and "
            + "who changed them last")
    @RequiresPermission(resource = OrderResources.FREIGHT_BUDGET_SETTINGS, action = Action.READ)
    public ApiResponse<FreightBudgetSettingResponse> budget(@AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(response(settings.view()));
    }

    @PutMapping("/api/v1/freight-settings/budget")
    @Operation(summary = "S2: change them (VC-14). The version read is required; each change that moves a value is "
            + "logged with the note; a save that changes nothing writes nothing and answers 200 unchanged. Applies to "
            + "estimates and bookings made afterwards, which snapshot the values they use. 400 VALIDATION_FAILED (outside "
            + "0..100, more than 2 decimals), 409 OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.FREIGHT_BUDGET_SETTINGS, action = Action.UPDATE)
    public ApiResponse<FreightBudgetSettingResponse> updateBudget(
            @Valid @RequestBody FreightBudgetSettingRequests.Update request, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(response(settings.update(request.version(), request.contingencyPercent(),
                request.overrunThresholdPercent(), request.note(), user.userId())));
    }

    @GetMapping("/api/v1/freight-settings/budget/changes")
    @Operation(summary = "S3: the change log, newest first")
    @RequiresPermission(resource = OrderResources.FREIGHT_BUDGET_SETTINGS, action = Action.READ)
    public ApiResponse<PageResponse<FreightBudgetSettingChangeResponse>> budgetChanges(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + Pages.DEFAULT_PAGE_SIZE) int size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(Pages.toResponse(settings.changes(page, size), c -> new FreightBudgetSettingChangeResponse(
                c.id(), c.changedAt(), c.changedById(), c.changedByName(), c.contingencyBefore(), c.contingencyAfter(),
                c.thresholdBefore(), c.thresholdAfter(), c.note())));
    }

    private static FreightBudgetSettingResponse response(FreightBudgetSettingService.View view) {
        return new FreightBudgetSettingResponse(view.contingencyPercent(), view.overrunThresholdPercent(),
                view.version(), view.updatedAt(), view.updatedByName());
    }
}
