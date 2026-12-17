package com.stockflow.fulfillment.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.fulfillment.internal.service.OrderProgressService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * An order's progress by delivery batch, read-only (quote rework plan §8.2, THIET-KE-DU-LIEU k.6): the back office's
 * view for Sales and the customer's own. Both under the order's permission, {@code sales-orders:READ} - Sales follow the
 * warehouse's work without holding any {@code fulfillment-*} permission. Served by fulfillment, which holds the picks,
 * the carton checks and the vehicles; the order module may not depend on it.
 */
@RestController
@RequestMapping("/api/v1/fulfillment/orders")
@Tag(name = "Fulfillment - order progress", description = "An order's ten steps by delivery batch, read-only")
class OrderProgressController {

    private final OrderProgressService progress;

    OrderProgressController(OrderProgressService progress) {
        this.progress = progress;
    }

    @GetMapping("/{orderId}/progress")
    @Operation(summary = "The ten steps of each delivery batch of an order - CONTRACT, PAYMENT, PRODUCTION, RECEIVING, "
            + "PICKING, CARTON_CHECK, VEHICLE, DEPARTED, IN_TRANSIT, DELIVERED - each DONE / CURRENT / TODO / SKIPPED "
            + "with when (at), when expected (expectedAt), who holds it while it waits (holder: role and name) and, on "
            + "the step it stops, why the batch is stuck (HOLD_<reason>, SHIPPING_WAREHOUSE_NOT_CHOSEN, "
            + "PRODUCTION_CLOSED_SHORT, DELIVERY_FAILED, DELIVERY_SHORTFALL, a delay alert type; one at most). An order "
            + "without delivery batches has one batch with no id and seq 0. Back office only; a warehouse manager "
            + "reads the orders of their warehouses; others 404")
    @RequiresPermission(resource = FulfillmentResources.ORDERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<OrderProgressService.Progress> staff(@PathVariable UUID orderId,
                                                            @AuthenticatedUser CurrentUser user) {
        // A customer holds sales-orders:READ too, for their own orders: this view names the shop's people and holds.
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(progress.staff(orderId, user));
    }

    @GetMapping("/me/{orderId}/progress")
    @Operation(summary = "The signed-in customer's own order, by delivery batch, in five stages - CONTRACT, PAYMENT, "
            + "PREPARING, SHIPPING, DELIVERED - each DONE / CURRENT / TODO / SKIPPED with when and when expected and "
            + "whether it waits for the customer (yourTurn); no holder, reason or money. Someone else's order, or a "
            + "DRAFT one, is 404")
    @RequiresPermission(resource = FulfillmentResources.ORDERS, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<OrderProgressService.CustomerProgress> mine(@PathVariable UUID orderId,
                                                                   @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(progress.mine(orderId, user));
    }
}
