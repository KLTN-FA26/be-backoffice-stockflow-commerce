package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.controller.dto.CostRequestRequests;
import com.stockflow.order.internal.domain.CostRequest;
import com.stockflow.order.internal.service.CostRequestService;
import com.stockflow.order.internal.service.CostRequestService.AskCommand;
import com.stockflow.order.internal.service.CostRequestService.Filter;
import com.stockflow.order.internal.service.CostRequestService.RequestView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * The pricing requests, the Accountant's queue "waiting for a cost" (ADR-0021; BR-Q20, BR-Q21; THIET-KE k.2). Read by
 * Sales (the customers they act for), the Sales Manager, the Accountant and the administrator; Sales ask for a cost
 * and cancel a request. No cost in any answer: Sales read it too. Staff only.
 */
@RestController
@Tag(name = "Cost requests", description = "Customer SKUs waiting for a cost sheet")
@PermissionResource(
        code = OrderResources.COST_REQUESTS,
        group = "Sales",
        label = "Pricing requests",
        route = "/admin/cost-requests",
        apiPath = "/api/v1/cost-requests",
        actions = {Action.READ, Action.CREATE, Action.UPDATE})
class CostRequestController {

    private static final SortWhitelist SORT = SortWhitelist.of("dueAt", "openedAt", "sku").withDefaultUpdated();

    private final CostRequestService costRequests;

    CostRequestController(CostRequestService costRequests) {
        this.costRequests = costRequests;
    }

    @GetMapping("/api/v1/cost-requests")
    @Operation(summary = "The queue (\"Chờ giá vốn\"): status OPEN | FULFILLED | CANCELLED; overdue: open and past "
            + "(true) or before (false) its due time. Sales Staff see the customers they act for")
    @RequiresPermission(resource = OrderResources.COST_REQUESTS, action = Action.READ)
    public ApiResponse<PageResponse<RequestView>> list(
            @RequestParam(required = false) CostRequest.Status status,
            @RequestParam(required = false) Boolean overdue,
            @RequestParam(required = false) UUID customerId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + Pages.DEFAULT_PAGE_SIZE) int size,
            @RequestParam(required = false) String sort,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(Pages.toResponse(costRequests.list(user, new Filter(status, overdue, customerId),
                Pages.of(page, size, SORT.parse(sort)))));
    }

    @PostMapping("/api/v1/cost-requests")
    @Operation(summary = "Ask for a cost of a SKU (\"Yêu cầu giá vốn\"): joins the SKU's open request or opens one. "
            + "400 VALIDATION_FAILED; 404 CUSTOMER_SKU_NOT_FOUND, NOT_FOUND (quote); 409 COST_SHEET_SKU_INACTIVE, "
            + "CUSTOMER_OWNED_BY_OTHER_SALES, INVALID_QUOTE_TRANSITION (cancelled quote)")
    @RequiresPermission(resource = OrderResources.COST_REQUESTS, action = Action.CREATE)
    public ApiResponse<RequestView> ask(@Valid @RequestBody CostRequestRequests.Ask request,
                                        @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(costRequests.ask(user, new AskCommand(request.sku(), request.cartons(),
                request.quoteId())));
    }

    @PostMapping("/api/v1/cost-requests/{id}/cancellation")
    @Operation(summary = "Cancel a request, saying why. 404 NOT_FOUND; 409 COST_REQUEST_NOT_OPEN, OPTIMISTIC_LOCK, "
            + "CUSTOMER_OWNED_BY_OTHER_SALES")
    @RequiresPermission(resource = OrderResources.COST_REQUESTS, action = Action.UPDATE)
    public ApiResponse<RequestView> cancel(@PathVariable UUID id,
                                           @Valid @RequestBody CostRequestRequests.Cancel request,
                                           @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(costRequests.cancel(user, id, request.version(), request.reason()));
    }
}
