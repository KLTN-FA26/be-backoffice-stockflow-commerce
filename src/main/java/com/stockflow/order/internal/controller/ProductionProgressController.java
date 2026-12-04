package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.service.ProductionProgressService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * "Tiến độ đơn của khách" (role screens G-1; QUYET-DINH B6): where each delivery batch of the orders in progress stands,
 * for Sales to tell their customers when the goods come - with no producer, slip, dispatch, capacity figure or
 * acceptance note, which stay on the coordinator's schedule. Under the schedule's own permission and rule
 * ({@code production-schedule:READ}, back office; a warehouse manager sees the orders shipping from their warehouses),
 * declared by {@link ProductionScheduleController}.
 *
 * <p>Handler methods are public, as on {@link OrderController}: the permission aspect needs a proxied public method.</p>
 */
@RestController
@RequestMapping("/api/v1/production-progress")
@Tag(name = "Production schedule")
class ProductionProgressController {

    /**
     * A page of batches, and how many distinct orders every matching batch belongs to.
     *
     * @param orderCount distinct orders among all the rows that match, not only this page's
     */
    @Schema(name = "ProductionProgress")
    record ProductionProgressResponse(PageResponse<ProductionProgressService.ProgressRow> rows, long orderCount) {
    }

    private final ProductionProgressService progress;

    ProductionProgressController(ProductionProgressService progress) {
        this.progress = progress;
    }

    @GetMapping
    @Operation(summary = "The delivery batches of the orders in progress (CONFIRMED to PARTIALLY_FULFILLED, ON_HOLD) "
            + "still to be delivered - waiting for stock, ready or on their way - each with its window in force, "
            + "lateness, cartons needed and held per line, its production order (no producer), the print sample "
            + "waiting for the customer and its open delay alerts. view: ALL (default), WAITING_STOCK, AWAITING_SAMPLE, "
            + "AT_RISK (an open delay alert; DELIVERY_LATE only for holders of delivery-delay-alerts:READ); "
            + "responsibleToMe: the customers the caller owns or covers today (none for a caller who owns or covers "
            + "none); customerId; "
            + "salesOrderId. Ordered by window start, order number, batch. orderCount: distinct orders of every match. "
            + "size at most 100; 400 VALIDATION_FAILED for an unknown view")
    @RequiresPermission(resource = OrderResources.PRODUCTION_SCHEDULE, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<ProductionProgressResponse> progress(
            @RequestParam(required = false) String view,
            @RequestParam(defaultValue = "false") boolean responsibleToMe,
            @RequestParam(required = false) UUID customerId,
            @RequestParam(required = false) UUID salesOrderId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        ProductionProgressService.Progress found = progress.progress(new ProductionProgressService.Query(
                ProductionProgressService.View.of(view), responsibleToMe, customerId, salesOrderId, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size, user.userId(),
                user.can(OrderResources.DELIVERY_DELAY_ALERTS, Action.READ)));
        return ApiResponse.ok(new ProductionProgressResponse(found.rows(), found.orderCount()));
    }
}
