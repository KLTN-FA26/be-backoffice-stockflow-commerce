package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.order.internal.controller.dto.CustomerHistoryResponses;
import com.stockflow.order.internal.service.CustomerSalesHistoryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * The customer history card (B3.2; THIET-KE k.5; KE-HOACH 3.9), beside {@code /orders/credit-position}: worked out when
 * opened. Two endpoints, two audiences - Sales' card has no cost or margin field; the margins card is behind
 * {@code sales-customer-history-margins:READ}, the Sales Manager's only (review SOAT-LUONG-A A1).
 */
@RestController
@RequestMapping("/api/v1/orders/customer-history")
@Tag(name = "Orders")
@PermissionResource(
        code = OrderResources.CUSTOMER_HISTORY_MARGINS,
        group = "Sales",
        label = "Customer history: margins",
        apiPath = "/api/v1/orders/customer-history/{customerId}/margins",
        actions = {Action.READ})
class CustomerHistoryController {

    private final CustomerSalesHistoryService history;

    CustomerHistoryController(CustomerSalesHistoryService history) {
        this.history = history;
    }

    @GetMapping("/{customerId}")
    @Operation(summary = "A customer's history for Sales: orders sold, revenue of 12 months, first and latest order, "
            + "what is overdue, failed deliveries, returns, and the price each SKU was last sold at - no cost, no margin",
            description = "skus: the SKUs to show the last price of (repeat or comma-separate, at most 100); none: the "
                    + "50 sold most recently. 403 for a portal customer; 404 CUSTOMER_NOT_FOUND; 409 "
                    + "CUSTOMER_OWNED_BY_OTHER_SALES for a customer the reader does not act for (holders of "
                    + "sales-customer-history-margins:READ read every customer)")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.READ)
    public ApiResponse<CustomerHistoryResponses.Summary> summary(
            @PathVariable UUID customerId, @RequestParam(name = "skus", required = false) List<String> skus,
            @AuthenticatedUser CurrentUser user) {
        CustomerSalesHistoryService.Summary found = history.summary(user, customerId, skus);
        return ApiResponse.ok(new CustomerHistoryResponses.Summary(found.customerId(), found.completedOrders(),
                found.revenue12m(), found.firstOrderAt(), found.latestOrderAt(), found.overdueAmount(),
                found.hasOverdue(), found.failedDeliveries(), found.returns(), found.skus().stream()
                .map(s -> new CustomerHistoryResponses.LastSoldSku(s.sku(), s.lastSoldUnitPrice(), s.lastSoldOn(),
                        s.lastOrderNumber())).toList()));
    }

    @GetMapping("/{customerId}/margins")
    @Operation(summary = "A customer's latest sales of each SKU with the cost at the time and the margin on the price "
            + "(Sales Manager)",
            description = "From the price band each converted quote was sent with; at most 20 sales a SKU, newest "
                    + "first; costAtTheTime null for a quote sent before the band was kept. skus as the summary. 403 "
                    + "without sales-customer-history-margins:READ or for a portal customer; 404 CUSTOMER_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.CUSTOMER_HISTORY_MARGINS, action = Action.READ)
    public ApiResponse<CustomerHistoryResponses.Margins> margins(
            @PathVariable UUID customerId, @RequestParam(name = "skus", required = false) List<String> skus,
            @AuthenticatedUser CurrentUser user) {
        CustomerSalesHistoryService.Margins found = history.margins(user, customerId, skus);
        return ApiResponse.ok(new CustomerHistoryResponses.Margins(found.customerId(), found.skus().stream()
                .map(s -> new CustomerHistoryResponses.SkuSales(s.sku(), s.sales().stream()
                        .map(x -> new CustomerHistoryResponses.Sale(x.orderNumber(), x.soldOn(), x.unitPrice(),
                                x.costAtTheTime(), x.marginOnPrice())).toList())).toList()));
    }
}
