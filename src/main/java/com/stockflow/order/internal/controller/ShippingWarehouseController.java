package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.service.OrderWarehouseVisibility;
import com.stockflow.order.internal.service.ShippingWarehouseService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The shipping warehouse of an order of a contract, and its stock held there (4B-7, kltn-docs 17 §4.2 steps 2-3,
 * BR-21, BR-22; 20 §5.6). Guarded by {@code sales-order-shipping-warehouses} with scope ALL - every customer's order,
 * from the back office; the portal customer is never granted it.
 *
 * <p>The options carry each warehouse's capacity board figures only for a caller who may read the board
 * ({@code warehouse-capacity:READ}; role screens W-1, QUYET-DINH B3): Sales choose with the board's one warning and the
 * reason a change is locked, and the m³ figures are left out of what they are sent, not merely hidden by the
 * screen.</p>
 *
 * <p>Handler methods are public, as on {@link OrderController}: the permission aspect needs a proxied public method.</p>
 */
@RestController
@RequestMapping("/api/v1/orders")
@Tag(name = "Orders")
@PermissionResource(
        code = OrderResources.SHIPPING_WAREHOUSES,
        group = "Sales",
        label = "Order shipping warehouses",
        route = "/sales/orders",
        apiPath = "/api/v1/orders/{orderId}/shipping-warehouse",
        actions = {Action.READ, Action.UPDATE})
class ShippingWarehouseController {

    /** The warehouse Sales chooses. */
    @Schema(name = "ChooseShippingWarehouseRequest")
    record ChooseRequest(@NotNull(message = "warehouseId is required") UUID warehouseId) {
    }

    private final ShippingWarehouseService shippingWarehouses;
    private final OrderWarehouseVisibility visibility;
    /** 17 BR-32: the choice, recorded as done on the owner's behalf when someone else makes it. */
    private final com.stockflow.order.internal.service.OrderOperations operations;
    /** Owner decision 2026-12-06: the warehouse the order's quote priced its freight from. */
    private final com.stockflow.order.internal.service.QuotedShippingWarehouse quoted;
    /** Quote rework 18/12 (HOP-DONG-API §8.1): the route an order drawn from a pricing request follows. */
    private final com.stockflow.order.internal.service.OrderRouteReads routes;

    ShippingWarehouseController(ShippingWarehouseService shippingWarehouses, OrderWarehouseVisibility visibility,
                                com.stockflow.order.internal.service.OrderOperations operations,
                                com.stockflow.order.internal.service.QuotedShippingWarehouse quoted,
                                com.stockflow.order.internal.service.OrderRouteReads routes) {
        this.routes = routes;
        this.quoted = quoted;
        this.operations = operations;
        this.shippingWarehouses = shippingWarehouses;
        this.visibility = visibility;
    }

    @GetMapping("/{orderId}/route")
    @Operation(summary = "The route an order follows (quote rework 18/12): for an order drawn from a pricing request, "
            + "its locked route's warehouse and each line's producer, read-only - changed only by a route change; "
            + "fromRoute false and nothing else for an order without one. producer is null on every line for a caller "
            + "with neither production-dispatch:READ nor production-pricing-routes:READ")
    @RequiresPermission(resource = OrderResources.ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<com.stockflow.order.internal.service.OrderRouteReads.OrderRoute> route(
            @PathVariable UUID orderId, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        visibility.requireVisible(orderId, user);
        return ApiResponse.ok(routes.of(orderId, user));
    }

    @GetMapping("/{orderId}/shipping-warehouse/options")
    @Operation(summary = "The warehouses an order of a contract may ship from, best first: whole cartons of each line "
            + "available to promise at each, and each warehouse's room - projected free, pending, free if all approved "
            + "(m³) - with the volume to be produced there and a warning when it does not fit (17 §4.2 step 2, BR-25; "
            + "06 §4.6). A warning, never a refusal; capacityComputed true. The m³ figures (projectedFreeM3, pendingM3, "
            + "freeIfAllApprovedM3, neededM3) are absent for a caller without warehouse-capacity:READ; the warnings "
            + "stay. changeLock: why the warehouse cannot be changed now - NONE, ORDER_STATUS, STOCK_HELD or "
            + "PRODUCTION_ORDER_SENT, the first that applies. Order (C3, 17 §4.2 step 2): warehouses "
            + "holding every line; then those with room for what is still to be produced, larger projected free first; "
            + "then more available cartons; then code. quotedWarehouse {warehouseId, warehouseCode, warehouseName}: "
            + "the warehouse the order's quote priced its freight from (owner decision 2026-12-06) - chosen by the "
            + "system when the order was confirmed, and the route the fee stays priced on whatever Sales choose; null "
            + "for an order no quote became or a quote without one")
    @RequiresPermission(resource = OrderResources.SHIPPING_WAREHOUSES, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<ShippingWarehouseService.Options> options(@PathVariable UUID orderId,
                                                                @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        // BR-SEC-002: a warehouse manager reads the options of an order of their warehouses only, and of those
        // options only their own warehouses' stock and room.
        visibility.requireVisible(orderId, user);
        ShippingWarehouseService.Options options = shippingWarehouses.options(orderId);
        Set<UUID> limit = OrderWarehouseVisibility.limitOf(user);
        boolean readsTheBoard = user.can(OrderResources.WAREHOUSE_CAPACITY, Action.READ);
        List<ShippingWarehouseService.Option> shown = options.warehouses().stream()
                .filter(option -> limit == null || limit.contains(option.warehouseId()))
                .map(option -> readsTheBoard ? option : option.withoutRoom())
                .toList();
        return ApiResponse.ok(new ShippingWarehouseService.Options(options.orderId(), options.chosenWarehouseId(),
                options.capacityComputed(), shown, options.changeLock(), quoted.quotedWarehouseOf(orderId)
                .map(ShippingWarehouseService.WarehouseRef::of).orElse(null)));
    }

    @PutMapping("/{orderId}/shipping-warehouse")
    @Operation(summary = "Choose the warehouse a confirmed order of a contract ships from (Sales): its stock is held "
            + "there by SKU, in whole cartons, as much as is available, with no deadline; the rest is topped up when "
            + "stock arrives. 409 ORDER_SHIPPING_WAREHOUSE_LOCKED for another warehouse once stock is held. The system "
            + "chooses the quote's warehouse itself when the order is confirmed (owner decision 2026-12-06); this "
            + "changes it, or chooses one when that could not be done. The fee is not repriced. Since the quote rework "
            + "(18/12) the Production Coordinator chooses, and only for an order without a pricing request: 409 "
            + "ORDER_SHIPPING_WAREHOUSE_FROM_ROUTE for one drawn from a request (its route's warehouse; a route change "
            + "moves it) - except a first choice for one CONFIRMED without a warehouse, its route's warehouse inactive "
            + "when it was confirmed")
    @RequiresPermission(resource = OrderResources.SHIPPING_WAREHOUSES, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<ShippingWarehouseService.Coverage> choose(@PathVariable UUID orderId,
                                                                @Valid @RequestBody ChooseRequest request,
                                                                @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(operations.chooseShippingWarehouse(orderId, request.warehouseId(), user.userId()));
    }

    @GetMapping("/{orderId}/stock-coverage")
    @Operation(summary = "How much of an order of a contract is held at its shipping warehouse: per line and per "
            + "delivery batch, the earliest batch served first (17 §4.2 step 3)")
    @RequiresPermission(resource = OrderResources.SHIPPING_WAREHOUSES, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<ShippingWarehouseService.Coverage> coverage(@PathVariable UUID orderId,
                                                                  @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        visibility.requireVisible(orderId, user);
        return ApiResponse.ok(shippingWarehouses.coverage(orderId));
    }
}
