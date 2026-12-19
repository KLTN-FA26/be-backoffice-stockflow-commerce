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
import com.stockflow.order.internal.domain.RouteChangeStatus;
import com.stockflow.order.internal.service.RouteChangeReads;
import com.stockflow.order.internal.service.RouteChangeService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Route changes as an exception (quote rework 18/12; HOP-DONG-API §5): the Production Coordinator asks and withdraws
 * ({@code CREATE}), the Accountant costs ({@code UPDATE}), the Sales Manager approves or rejects a change whose cost rose
 * ({@code APPROVE}, four eyes). Staff only; every holder of READ reads every customer's changes - they all read every
 * customer's routes. Handler methods are public: the permission aspect needs a proxied public method.
 */
@RestController
@Tag(name = "Route changes", description = "Changing a costed pricing request's warehouse or producers")
@PermissionResource(
        code = OrderResources.ROUTE_CHANGES,
        group = "Production",
        label = "Route change requests",
        route = "/production/route-changes",
        apiPath = "/api/v1/route-changes",
        actions = {Action.VIEW_PAGE, Action.READ, Action.CREATE, Action.UPDATE, Action.APPROVE})
class RouteChangeController {

    record AskLine(@NotNull(message = "lineId is required") UUID lineId,
                   @NotNull(message = "producerId is required") UUID producerId) {
    }

    @Schema(name = "AskRouteChange")
    record AskBody(@NotNull(message = "version is required") Long version,
                   @Schema(description = "Another warehouse; null keeps the route's") UUID warehouseId,
                   @Schema(description = "Only the lines whose producer changes")
                   @Size(max = 50, message = "at most 50 lines") List<@Valid @NotNull AskLine> lines,
                   @NotBlank(message = "reason is required") @Size(max = 1000, message = "reason is at most 1000 characters")
                   String reason) {
    }

    record CostLine(@NotNull(message = "lineId is required") UUID lineId,
                    @NotNull(message = "unitCost is required") @DecimalMin(value = "1", message = "unitCost is above 0")
                    BigDecimal unitCost) {
    }

    @Schema(name = "CostRouteChange")
    record CostBody(@NotNull(message = "version is required") Long version,
                    @Schema(description = "Null: the company's cost validity from today") LocalDate validUntil,
                    @Size(max = 500, message = "note is at most 500 characters") String note,
                    @NotNull(message = "lines is required") @Size(min = 1, max = 50, message = "1 to 50 lines")
                    List<@Valid @NotNull CostLine> lines) {
    }

    @Schema(name = "ApproveRouteChange")
    record ApproveBody(@NotNull(message = "version is required") Long version,
                       @Size(max = 500, message = "note is at most 500 characters") String note) {
    }

    @Schema(name = "RouteChangeReason")
    record ReasonBody(@NotNull(message = "version is required") Long version,
                      @NotBlank(message = "reason is required") @Size(max = 500, message = "reason is at most 500 characters")
                      String reason) {
    }

    private final RouteChangeService changes;
    private final RouteChangeReads reads;

    RouteChangeController(RouteChangeService changes, RouteChangeReads reads) {
        this.changes = changes;
        this.reads = reads;
    }

    @GetMapping("/api/v1/route-changes")
    @Operation(summary = "Route changes, open ones first then the latest changed; filter by status and pricing request. "
            + "Costs only for sales-cost-sheets:READ")
    @RequiresPermission(resource = OrderResources.ROUTE_CHANGES, action = Action.READ)
    public ApiResponse<PageResponse<RouteChangeReads.View>> list(
            @RequestParam(required = false) RouteChangeStatus status,
            @RequestParam(required = false) UUID pricingRequestId,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(required = false) @Min(1) @Max(Pages.MAX_PAGE_SIZE) Integer size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(reads.page(status == null ? null : status.name(), pricingRequestId, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size, user));
    }

    @GetMapping("/api/v1/route-changes/{id}")
    @Operation(summary = "One route change. 404 ROUTE_CHANGE_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.ROUTE_CHANGES, action = Action.READ)
    public ApiResponse<RouteChangeReads.View> one(@PathVariable UUID id, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(reads.one(id, user));
    }

    @GetMapping("/api/v1/pricing-requests/{id}/route-changes")
    @Operation(summary = "The route changes of one pricing request, open ones first")
    @RequiresPermission(resource = OrderResources.ROUTE_CHANGES, action = Action.READ)
    public ApiResponse<PageResponse<RouteChangeReads.View>> ofRequest(
            @PathVariable UUID id, @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(required = false) @Min(1) @Max(Pages.MAX_PAGE_SIZE) Integer size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(reads.page(null, id, page, size == null ? Pages.DEFAULT_PAGE_SIZE : size, user));
    }

    @PostMapping("/api/v1/pricing-requests/{id}/route-changes")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Ask to change a COSTED or QUOTED request's warehouse and/or some lines' producers, with a "
            + "reason (Production Coordinator). 409 ROUTE_CHANGE_NOT_ALLOWED (details.reason NOT_COSTED, ALREADY_OPEN, "
            + "NOTHING_CHANGES), ROUTE_CHANGE_PRODUCTION_SENT (details.productionOrderIds), "
            + "ORDER_SHIPPING_WAREHOUSE_LOCKED (another warehouse while stock is held at the order's), the route lock's "
            + "refusals, OPTIMISTIC_LOCK (the request's version)")
    @RequiresPermission(resource = OrderResources.ROUTE_CHANGES, action = Action.CREATE)
    public ApiResponse<RouteChangeReads.View> ask(@PathVariable UUID id, @Valid @RequestBody AskBody body,
                                                  @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        Map<UUID, UUID> byLine = new LinkedHashMap<>();
        if (body.lines() != null) {
            body.lines().forEach(l -> byLine.put(l.lineId(), l.producerId()));
        }
        return ApiResponse.ok(reads.view(changes.ask(id, new RouteChangeService.AskCommand(body.version(),
                body.warehouseId(), byLine, body.reason()), user.userId()), user));
    }

    @PostMapping("/api/v1/route-changes/{id}/costing")
    @Operation(summary = "Cost each line the change touches (Accountant). No cost above its current one: APPLIED at "
            + "once - new route version, ROUTE_CHANGE cost sheets, DRAFT production orders it concerns cancelled, the "
            + "order moved to the new warehouse; otherwise AWAITING_APPROVAL. 400 PRICING_COSTS_INCOMPLETE; 409 "
            + "ROUTE_CHANGE_NOT_ALLOWED, ROUTE_CHANGE_PRODUCTION_SENT, ORDER_SHIPPING_WAREHOUSE_LOCKED, OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.ROUTE_CHANGES, action = Action.UPDATE)
    public ApiResponse<RouteChangeReads.View> cost(@PathVariable UUID id, @Valid @RequestBody CostBody body,
                                                   @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        Map<UUID, BigDecimal> byLine = new LinkedHashMap<>();
        body.lines().forEach(l -> byLine.put(l.lineId(), l.unitCost()));
        return ApiResponse.ok(reads.view(changes.cost(id, new RouteChangeService.CostCommand(body.version(),
                body.validUntil(), body.note(), byLine), user.userId()), user));
    }

    @PostMapping("/api/v1/route-changes/{id}/approval")
    @Operation(summary = "Approve a change whose cost rose (Sales Manager; never who asked or costed it): applied as a "
            + "costing without a rise is. 403 ROUTE_CHANGE_SAME_PERSON; 409 ROUTE_CHANGE_NOT_ALLOWED, "
            + "ROUTE_CHANGE_STALE, ROUTE_CHANGE_PRODUCTION_SENT, ORDER_SHIPPING_WAREHOUSE_LOCKED, OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.ROUTE_CHANGES, action = Action.APPROVE)
    public ApiResponse<RouteChangeReads.View> approve(@PathVariable UUID id, @Valid @RequestBody ApproveBody body,
                                                      @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(reads.view(changes.approve(id, body.version(), body.note(), user.userId()), user));
    }

    @PostMapping("/api/v1/route-changes/{id}/rejection")
    @Operation(summary = "Reject a change whose cost rose, with a reason (Sales Manager): the route and costs stay. "
            + "403 ROUTE_CHANGE_SAME_PERSON; 409 ROUTE_CHANGE_NOT_ALLOWED, OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.ROUTE_CHANGES, action = Action.APPROVE)
    public ApiResponse<RouteChangeReads.View> reject(@PathVariable UUID id, @Valid @RequestBody ReasonBody body,
                                                     @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(reads.view(changes.reject(id, body.version(), body.reason(), user.userId()), user));
    }

    @PostMapping("/api/v1/route-changes/{id}/withdrawal")
    @Operation(summary = "Withdraw a change still waiting, with a reason (Production Coordinator). 409 "
            + "ROUTE_CHANGE_NOT_ALLOWED, OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.ROUTE_CHANGES, action = Action.CREATE)
    public ApiResponse<RouteChangeReads.View> withdraw(@PathVariable UUID id, @Valid @RequestBody ReasonBody body,
                                                       @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(reads.view(changes.withdraw(id, body.version(), body.reason(), user.userId()), user));
    }
}
