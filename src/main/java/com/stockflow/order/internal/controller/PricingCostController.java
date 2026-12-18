package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.service.PricingCostService;
import com.stockflow.order.internal.service.PricingRequestViews;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The costs of a pricing request (quote rework 18/12, HOP-DONG-API §4.2, §4.3): the Accountant enters one unit cost per
 * line, freight included, and the Accountant, the Sales Manager and the coordinator read them back with their bands.
 * Behind {@code sales-cost-sheets}, which {@link CostSheetController} declares - Sales Staff hold no grant on it, so no
 * Sales Staff ever reads a cost. Staff only.
 */
@RestController
@Tag(name = "Pricing costs", description = "The unit costs of a pricing request's lines")
class PricingCostController {

    private final PricingCostService costs;

    PricingCostController(PricingCostService costs) {
        this.costs = costs;
    }

    record CostLineBody(@NotNull UUID lineId, @NotNull @DecimalMin("1") BigDecimal unitCost) {
    }

    @Schema(name = "EnterPricingCosts")
    record CostsBody(@NotNull Long version, LocalDate validUntil, @Size(max = 500) String note,
                     @NotNull @Size(min = 1, max = 50) List<@Valid @NotNull CostLineBody> lines) {
    }

    @PostMapping("/api/v1/pricing-requests/{id}/costs")
    @Operation(summary = "Enter one unit cost per line (VND per piece, freight included): AWAITING_COST → COSTED. "
            + "validUntil defaults to today plus the policy's validity. 400 PRICING_COSTS_INCOMPLETE, "
            + "COST_SHEET_VALIDITY_INVALID; 409 PRICING_REQUEST_STATE_INVALID, OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.COST_SHEETS, action = Action.CREATE)
    public ApiResponse<PricingRequestViews.Costs> enter(@PathVariable UUID id, @Valid @RequestBody CostsBody body,
                                                        @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(costs.enter(user, id, new PricingCostService.Enter(body.version(), body.validUntil(),
                body.note(), body.lines().stream()
                .map(l -> new PricingCostService.LineCost(l.lineId(), l.unitCost())).toList())));
    }

    @GetMapping("/api/v1/pricing-requests/{id}/costs")
    @Operation(summary = "The request's costs in force with their bands and history. 404 PRICING_REQUEST_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.COST_SHEETS, action = Action.READ)
    public ApiResponse<PricingRequestViews.Costs> read(@PathVariable UUID id, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(costs.costs(user, id));
    }
}
