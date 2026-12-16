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
 * The margins card of the customer history: each SKU's latest sales with the cost at the time and the margin on the
 * price. {@code sales-customer-history-margins:READ}, the Sales Manager's and the Accountant's (owner decision
 * 16/12/2026), never Sales Staff's, the Production Coordinator's or the customer's: holding the unit costs
 * ({@code sales-cost-sheets:READ}) does not open a deal's margin (review SOAT-LUONG-A A1). Its own class because a
 * controller declares one permission resource.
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
class CustomerHistoryMarginsController {

    private final CustomerSalesHistoryService history;

    CustomerHistoryMarginsController(CustomerSalesHistoryService history) {
        this.history = history;
    }

    @GetMapping("/{customerId}/margins")
    @Operation(summary = "A customer's latest sales of each SKU with the cost at the time and the margin on the price "
            + "(Sales Manager, Accountant)",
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
