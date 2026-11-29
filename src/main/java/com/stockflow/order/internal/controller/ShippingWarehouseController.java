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

    /**
     * The options as the choosing dialog shows them (17 §4.2 step 2, BR-25; 06 §4.6 step 5, decided again 2026-11-29):
     * stock per warehouse and one warning, {@code exceedsProjected} - "the warehouse may lack room, ask the Production
     * Coordinator first" - but none of the board's m³, which only the Production Coordinator and the warehouse manager
     * read, on the board itself. The ranking still uses the room, server side.
     */
    @Schema(name = "ShippingWarehouseOptions")
    record OptionsResponse(UUID orderId, UUID chosenWarehouseId, boolean capacityComputed,
                           List<OptionResponse> warehouses) {

        static OptionsResponse of(ShippingWarehouseService.Options options) {
            return new OptionsResponse(options.orderId(), options.chosenWarehouseId(), options.capacityComputed(),
                    options.warehouses().stream().map(o -> new OptionResponse(o.warehouseId(), o.warehouseCode(),
                            o.warehouseName(), o.holdsEveryLine(), o.availableCartons(), o.lines(),
                            o.exceedsProjected())).toList());
        }
    }

    /** @param exceedsProjected what would have to be produced there may not fit: warn, never refuse */
    @Schema(name = "ShippingWarehouseOption")
    record OptionResponse(UUID warehouseId, String warehouseCode, String warehouseName, boolean holdsEveryLine,
                          int availableCartons, List<ShippingWarehouseService.LineAvailability> lines,
                          boolean exceedsProjected) {
    }

    private final ShippingWarehouseService shippingWarehouses;
    private final OrderWarehouseVisibility visibility;
    /** 17 BR-32: the choice, recorded as done on the owner's behalf when someone else makes it. */
    private final com.stockflow.order.internal.service.OrderOperations operations;

    ShippingWarehouseController(ShippingWarehouseService shippingWarehouses, OrderWarehouseVisibility visibility,
                                com.stockflow.order.internal.service.OrderOperations operations) {
        this.operations = operations;
        this.shippingWarehouses = shippingWarehouses;
        this.visibility = visibility;
    }

    @GetMapping("/{orderId}/shipping-warehouse/options")
    @Operation(summary = "The warehouses an order of a contract may ship from, best first: whole cartons of each line "
            + "available to promise at each, and a warning when what would be produced there may not fit its room "
            + "(17 §4.2 step 2, BR-25; 06 §4.6). No m³: Sales do not read the capacity board (decided 2026-11-29). "
            + "A warning, never a refusal; capacityComputed true. Order (C3, 17 §4.2 step 2): warehouses "
            + "holding every line; then those with room for what is still to be produced, larger projected free first; "
            + "then more available cartons; then code")
    @RequiresPermission(resource = OrderResources.SHIPPING_WAREHOUSES, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<OptionsResponse> options(@PathVariable UUID orderId,
                                                                @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        // BR-SEC-002: a warehouse manager reads the options of an order of their warehouses only, and of those
        // options only their own warehouses' stock and room.
        visibility.requireVisible(orderId, user);
        ShippingWarehouseService.Options options = shippingWarehouses.options(orderId);
        Set<UUID> limit = OrderWarehouseVisibility.limitOf(user);
        if (limit != null) {
            options = new ShippingWarehouseService.Options(options.orderId(), options.chosenWarehouseId(),
                    options.capacityComputed(), options.warehouses().stream()
                    .filter(option -> limit.contains(option.warehouseId())).toList());
        }
        return ApiResponse.ok(OptionsResponse.of(options));
    }

    @PutMapping("/{orderId}/shipping-warehouse")
    @Operation(summary = "Choose the warehouse a confirmed order of a contract ships from (Sales): its stock is held "
            + "there by SKU, in whole cartons, as much as is available, with no deadline; the rest is topped up when "
            + "stock arrives. 409 ORDER_SHIPPING_WAREHOUSE_LOCKED for another warehouse once stock is held")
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
