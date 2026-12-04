package com.stockflow.fulfillment.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.fulfillment.internal.controller.dto.ConsolidationSettingRequests;
import com.stockflow.fulfillment.internal.controller.dto.ConsolidationSettingResponses.ConsolidationSettingChangeResponse;
import com.stockflow.fulfillment.internal.controller.dto.ConsolidationSettingResponses.ConsolidationSettingResponse;
import com.stockflow.fulfillment.internal.service.ConsolidationSettingService;
import com.stockflow.fulfillment.internal.service.ConsolidationSettings;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The consolidation switch (VC-13; HOP-DONG-API §3.2 S4-S6): whether a load plan may carry several customers' goods or
 * several addresses. Read by whoever plans loads, the Sales Manager and the administrator; switched, with a log, by the
 * System Admin. A switch applies to plans created afterwards; each plan keeps the value it was created under.
 */
@RestController
@Tag(name = "Consolidation setting", description = "Whether orders may share a vehicle")
@PermissionResource(code = FulfillmentResources.CONSOLIDATION_SETTINGS, group = "Fulfillment",
        label = "Consolidation setting", route = "/admin/freight-settings",
        apiPath = "/api/v1/fulfillment/consolidation-setting", actions = {Action.READ, Action.UPDATE})
class ConsolidationSettingController {

    private final ConsolidationSettingService settings;

    ConsolidationSettingController(ConsolidationSettingService settings) {
        this.settings = settings;
    }

    @GetMapping("/api/v1/fulfillment/consolidation-setting")
    @Operation(summary = "S4: whether load plans created now may combine customers or addresses (false by default: "
            + "one customer to one address per plan), with its version and who switched it last")
    @RequiresPermission(resource = FulfillmentResources.CONSOLIDATION_SETTINGS, action = Action.READ)
    public ApiResponse<ConsolidationSettingResponse> setting(@AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(response(settings.current()));
    }

    @PutMapping("/api/v1/fulfillment/consolidation-setting")
    @Operation(summary = "S5: switch it (VC-13), logged with the note; applies to plans created afterwards only. A save "
            + "that switches nothing writes nothing and answers 200 unchanged. 400 VALIDATION_FAILED, 409 "
            + "OPTIMISTIC_LOCK")
    @RequiresPermission(resource = FulfillmentResources.CONSOLIDATION_SETTINGS, action = Action.UPDATE)
    public ApiResponse<ConsolidationSettingResponse> switchSetting(
            @Valid @RequestBody ConsolidationSettingRequests.Update request, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(response(settings.change(request.version(), request.consolidationAllowed(),
                request.note(), user.userId())));
    }

    @GetMapping("/api/v1/fulfillment/consolidation-setting/changes")
    @Operation(summary = "S6: the change log of the switch, newest first")
    @RequiresPermission(resource = FulfillmentResources.CONSOLIDATION_SETTINGS, action = Action.READ)
    public ApiResponse<PageResponse<ConsolidationSettingChangeResponse>> changes(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + Pages.DEFAULT_PAGE_SIZE) int size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(Pages.toResponse(settings.changes(page, size), c -> new ConsolidationSettingChangeResponse(
                c.id(), c.changedAt(), c.changedById(), c.changedByName(), c.allowedBefore(), c.allowedAfter(),
                c.note())));
    }

    private static ConsolidationSettingResponse response(ConsolidationSettings.View view) {
        return new ConsolidationSettingResponse(view.consolidationAllowed(), view.version(), view.updatedAt(),
                view.updatedByName());
    }
}
