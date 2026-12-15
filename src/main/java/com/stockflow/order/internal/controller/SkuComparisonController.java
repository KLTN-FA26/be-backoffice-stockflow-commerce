package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.service.SkuComparisonService;
import com.stockflow.order.internal.service.SkuComparisonService.CostComparison;
import com.stockflow.order.internal.service.SkuComparisonService.SalesComparison;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * "Compared with the previous version" (ADR-0021; KE-HOACH 3.11.4b; BR-Q31; THIET-KE k.2): a revised SKU beside the
 * SKU of the design it revises. Three views for whoever reads the cost sheets, with the previous SKU's last cost
 * sheet; one for Sales from a quote line, under the quotes' grant and their customers only, with no cost at all. A SKU
 * that revises nothing answers {@code parent: null}. Staff only; the resources are declared by
 * {@code CostSheetController} and {@code QuoteController}.
 */
@RestController
@Tag(name = "Print comparison", description = "A revised SKU beside the SKU of the design it revises")
class SkuComparisonController {

    private final SkuComparisonService comparisons;

    SkuComparisonController(SkuComparisonService comparisons) {
        this.comparisons = comparisons;
    }

    @GetMapping("/api/v1/cost-requests/{id}/comparison")
    @Operation(summary = "The request's SKU beside the one it revises, with that one's last cost sheet. 404 NOT_FOUND")
    @RequiresPermission(resource = OrderResources.COST_SHEETS, action = Action.READ)
    public ApiResponse<CostComparison> ofRequest(@PathVariable UUID id, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(comparisons.ofRequest(id));
    }

    @GetMapping("/api/v1/cost-sheets/{id}/comparison")
    @Operation(summary = "The sheet's SKU beside the one it revises, with that one's last cost sheet. 404 "
            + "COST_SHEET_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.COST_SHEETS, action = Action.READ)
    public ApiResponse<CostComparison> ofSheet(@PathVariable UUID id, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(comparisons.ofSheet(id));
    }

    @GetMapping("/api/v1/customer-skus/{sku}/comparison")
    @Operation(summary = "The SKU beside the one it revises, with that one's last cost sheet. 404 "
            + "CUSTOMER_SKU_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.COST_SHEETS, action = Action.READ)
    public ApiResponse<CostComparison> ofSku(@PathVariable String sku, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(comparisons.ofSku(sku));
    }

    @GetMapping("/api/v1/quotes/lines/print-comparison")
    @Operation(summary = "For a quote line: the SKU beside the one it revises, print only, no cost. 404 "
            + "CUSTOMER_SKU_NOT_FOUND; 409 CUSTOMER_OWNED_BY_OTHER_SALES")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.READ)
    public ApiResponse<SalesComparison> forQuoteLine(@RequestParam String sku, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(comparisons.forSales(user, sku));
    }
}
