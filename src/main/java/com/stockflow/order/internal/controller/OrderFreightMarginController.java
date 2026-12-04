package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.controller.dto.OrderFreightMarginResponse;
import com.stockflow.order.internal.service.OrderFreightMarginService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Pricing plan 2026-12-03 section 5: the profit and loss of an order's carriage. Read under the freight P&L's grant
 * ({@code reporting-freight-pnl:READ}, owner decision 2026-12-04): the Sales Manager, the accountant and the
 * administrator; Sales, who hold the vehicle budget's READ to price with it, are refused (403). Where the screen goes is
 * open (D133); the period report is {@code GET /api/v1/reports/freight-pnl}.
 */
@RestController
@Tag(name = "Freight settings", description = "The contingency of the vehicle budget")
class OrderFreightMarginController {

    private final OrderFreightMarginService margins;

    OrderFreightMarginController(OrderFreightMarginService margins) {
        this.margins = margins;
    }

    @GetMapping("/api/v1/orders/{orderId}/freight-margin")
    @Operation(summary = "Pricing plan section 5: the order's SHIPPING_FEE against the vehicle budget its quote was "
            + "sent with, whole and per delivery batch, beside the shipping fee by distance that send suggested. Needs "
            + "reporting-freight-pnl:READ (Sales Manager, accountant, administrator; Sales get 403); staff only; "
            + "404 NOT_FOUND")
    @RequiresPermission(resource = OrderResources.FREIGHT_PNL, action = Action.READ)
    public ApiResponse<OrderFreightMarginResponse> margin(@PathVariable UUID orderId,
                                                          @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        OrderFreightMarginService.Margin m = margins.margin(user, orderId);
        return ApiResponse.ok(new OrderFreightMarginResponse(m.orderId(), m.orderNumber(), m.quoteId(),
                m.quoteRevision(), m.budgetStatus(), m.notPricedReason(), m.contingencyPercent(),
                m.shippingFeeCharged(), m.vehicleCost(), m.vehicleBudget(), m.distanceFee(), m.margin(),
                m.marginPercent(), m.batches().stream().map(b -> new OrderFreightMarginResponse.Batch(b.batchNo(),
                        b.charged(), b.vehicleCost(), b.vehicleBudget(), b.distanceFee(), b.margin())).toList()));
    }
}
