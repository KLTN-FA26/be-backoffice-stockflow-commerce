package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.service.PricingCostService;
import com.stockflow.order.internal.service.PricingFeasibilityService;
import com.stockflow.order.internal.service.PricingRequestViews;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * The Production Coordinator's step of a pricing request (owner decision 20/12, HOP-DONG-API §3, §4.1): the
 * confirmation that the delivery schedule can be met, and the facts the Accountant costs from - which list every
 * active producer able to print each line and every active warehouse, so they are behind
 * {@code production-pricing-routes:READ} (the coordinator and the Accountant) and never reach Sales (D10). The
 * resource keeps its code from the routing step it replaced. Staff only.
 */
@RestController
@Tag(name = "Pricing feasibility", description = "The coordinator's confirmation of a pricing request, and its costing "
        + "facts")
@PermissionResource(
        code = OrderResources.PRICING_ROUTES,
        group = "Production",
        label = "Pricing request confirmation",
        route = "/production/pricing-routes",
        apiPath = "/api/v1/pricing-requests",
        actions = {Action.VIEW_PAGE, Action.READ, Action.UPDATE})
class PricingFeasibilityController {

    private final PricingFeasibilityService feasibility;
    private final PricingCostService costs;

    PricingFeasibilityController(PricingFeasibilityService feasibility, PricingCostService costs) {
        this.feasibility = feasibility;
        this.costs = costs;
    }

    @Schema(name = "ConfirmPricingFeasibility")
    record ConfirmBody(@NotNull Long version, @Size(max = 1000) String note) {
    }

    @PostMapping("/api/v1/pricing-requests/{id}/feasibility-confirmation")
    @Operation(summary = "The coordinator confirms the delivery schedule can be met (AWAITING_ROUTE → AWAITING_COST); "
            + "with the costs of an identical earlier request in force they are reused and the request is COSTED. "
            + "No producer or warehouse is chosen. 404 PRICING_REQUEST_NOT_FOUND; 409 PRICING_REQUEST_NO_PRODUCER, "
            + "PRICING_REQUEST_STATE_INVALID, OPTIMISTIC_LOCK; 400 VALIDATION_FAILED")
    @RequiresPermission(resource = OrderResources.PRICING_ROUTES, action = Action.UPDATE)
    public ApiResponse<PricingRequestViews.Detail> confirm(@PathVariable UUID id, @Valid @RequestBody ConfirmBody body,
                                                           @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(feasibility.confirm(user, id,
                new PricingFeasibilityService.Confirm(body.version(), body.note())));
    }

    @GetMapping("/api/v1/pricing-requests/{id}/costing-facts")
    @Operation(summary = "\"Thông số tính giá\": everything the Accountant costs from, read only - with every active "
            + "warehouse and, per line, every active producer that prints its method - and the whole block as plain "
            + "text (copyText). 404 PRICING_REQUEST_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.PRICING_ROUTES, action = Action.READ)
    public ApiResponse<PricingRequestViews.CostingFacts> costingFacts(@PathVariable UUID id,
                                                                      @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(costs.facts(user, id));
    }
}
