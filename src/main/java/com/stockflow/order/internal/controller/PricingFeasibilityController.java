package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.service.PricingCostService;
import com.stockflow.order.internal.service.PricingRequestViews;
import com.stockflow.order.internal.service.PricingRouteService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The Production Coordinator's step of a pricing request (quote rework 18/12, HOP-DONG-API §3, §4.1): the routing
 * facts, the lock of the warehouse and a producer per line, and the facts the Accountant costs from - which carry the
 * producers, so they are behind {@code production-pricing-routes:READ} (the coordinator and the Accountant) and never
 * reach Sales (D10). Staff only.
 */
@RestController
@Tag(name = "Pricing routes", description = "The warehouse and producers of a pricing request, and its costing facts")
@PermissionResource(
        code = OrderResources.PRICING_ROUTES,
        group = "Production",
        label = "Pricing request routes",
        route = "/production/pricing-routes",
        apiPath = "/api/v1/pricing-requests",
        actions = {Action.VIEW_PAGE, Action.READ, Action.UPDATE})
class PricingRouteController {

    private final PricingRouteService routes;
    private final PricingCostService costs;

    PricingRouteController(PricingRouteService routes, PricingCostService costs) {
        this.routes = routes;
        this.costs = costs;
    }

    record RouteLineBody(@NotNull UUID lineId, @NotNull UUID producerId) {
    }

    @Schema(name = "LockPricingRoute")
    record RouteBody(@NotNull Long version, @NotNull UUID warehouseId, @Size(max = 1000) String productionNote,
                     @NotNull @Size(min = 1, max = 50) List<@Valid @NotNull RouteLineBody> lines) {
    }

    @GetMapping("/api/v1/pricing-requests/{id}/routing")
    @Operation(summary = "What the coordinator decides on: the batches' cartons and m³, the warehouses with their "
            + "capacity, per line the producers that print its method (plates, lead time), what was chosen last time. "
            + "404 PRICING_REQUEST_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.PRICING_ROUTES, action = Action.READ)
    public ApiResponse<PricingRequestViews.Routing> routing(@PathVariable UUID id,
                                                            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(routes.routing(user, id));
    }

    @PutMapping("/api/v1/pricing-requests/{id}/route")
    @Operation(summary = "Lock the route (AWAITING_ROUTE → AWAITING_COST) or correct it before any cost; with the "
            + "costs of an identical earlier request in force they are reused and the request is COSTED. 400 "
            + "PRICING_ROUTE_INCOMPLETE; 409 PRICING_ROUTE_WAREHOUSE_INVALID, PRICING_ROUTE_PRODUCER_INVALID, "
            + "PRICING_ROUTE_PRODUCER_CANNOT_PRINT, PRICING_REQUEST_STATE_INVALID, OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.PRICING_ROUTES, action = Action.UPDATE)
    public ApiResponse<PricingRequestViews.Detail> lock(@PathVariable UUID id, @Valid @RequestBody RouteBody body,
                                                        @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        Map<UUID, UUID> byLine = new LinkedHashMap<>();
        body.lines().forEach(l -> byLine.put(l.lineId(), l.producerId()));
        return ApiResponse.ok(routes.lock(user, id, new PricingRouteService.Lock(body.version(), body.warehouseId(),
                body.productionNote(), byLine)));
    }

    @GetMapping("/api/v1/pricing-requests/{id}/costing-facts")
    @Operation(summary = "\"Thông số tính giá\": everything the Accountant costs from, read only, with the whole "
            + "block as plain text (copyText). 404 PRICING_REQUEST_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.PRICING_ROUTES, action = Action.READ)
    public ApiResponse<PricingRequestViews.CostingFacts> costingFacts(@PathVariable UUID id,
                                                                      @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(costs.facts(user, id));
    }
}
