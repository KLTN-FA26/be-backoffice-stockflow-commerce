package com.stockflow.reporting.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.order.api.FreightPnlReport;
import com.stockflow.reporting.internal.controller.dto.FreightPnlReportResponse;
import com.stockflow.reporting.internal.service.FreightPnlReportReader;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * The freight P&L report (VC-15; owner decision 2026-12-04): per order, the shipping fee charged against the vehicle
 * budget its quote was sent with, over the months its contract was signed in. {@code reporting-freight-pnl:READ}, the
 * Sales Manager's, the accountant's and the administrator's (seeded by V20270204000130); the same grant reads one
 * order's figure ({@code GET /api/v1/orders/{orderId}/freight-margin}). Scope ALL: carriage is the business's.
 */
@RestController
@RequestMapping("/api/v1/reports/freight-pnl")
@Tag(name = "Freight P&L report", description = "Freight charged against the vehicle budget, per order (VC-15)")
@PermissionResource(
        code = ReportingResources.FREIGHT_PNL,
        group = "Reports",
        label = "Freight P&L",
        route = "/reports/freight-pnl",
        apiPath = "/api/v1/reports/freight-pnl",
        actions = {Action.VIEW_PAGE, Action.READ})
class FreightPnlReportController {

    private static final String SORT = "margin (default, ascending: the worst first), marginPercent, "
            + "shippingFeeCharged, vehicleBudget, contractSignedOn or orderNumber, with ,asc or ,desc; empty values last";

    private final FreightPnlReportReader reports;

    FreightPnlReportController(FreightPnlReportReader reports) {
        this.reports = reports;
    }

    @GetMapping
    @Operation(summary = "The freight P&L of the orders whose contract was signed in the months asked",
            description = "Needs reporting-freight-pnl:READ. An order belongs to the month its first contract was "
                    + "signed. Each row is the order's freight margin with its customer. Totals cover every order of "
                    + "the filter: shippingFeeCharged and vehicleCost over all, vehicleBudget, margin and "
                    + "marginPercent over the priced orders only (marginPercent = margin x 100 / vehicleBudget). 400 "
                    + "VALIDATION_FAILED for a period ending before it starts or longer than 12 months, or not "
                    + "YYYY-MM; 404 CUSTOMER_NOT_FOUND for an unknown customer.")
    @RequiresPermission(resource = ReportingResources.FREIGHT_PNL, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<FreightPnlReportResponse> report(
            @Parameter(description = "The first month, YYYY-MM") @RequestParam String from,
            @Parameter(description = "The last month, YYYY-MM, inclusive; at most 12 months counting from")
            @RequestParam String to,
            @Parameter(description = "One customer") @RequestParam(required = false) UUID customerId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @Parameter(description = SORT) @RequestParam(required = false) String sort,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        FreightPnlReportReader.Result result = reports.report(from, to, customerId, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size, sort);
        FreightPnlReport.Report r = result.report();
        FreightPnlReport.Totals t = r.totals();
        return ApiResponse.ok(new FreightPnlReportResponse(r.from().toString(), r.to().toString(),
                new FreightPnlReportResponse.Totals(t.shippingFeeCharged(), t.vehicleCost(), t.vehicleBudget(),
                        t.margin(), t.marginPercent(), t.orders()),
                r.rows().map(row -> toRow(row, result.customers().get(row.customerId())))));
    }

    private static FreightPnlReportResponse.Row toRow(FreightPnlReport.Row row, CustomerSummary customer) {
        return new FreightPnlReportResponse.Row(row.orderId(), row.orderNumber(), row.quoteId(), row.quoteRevision(),
                row.budgetStatus(), row.notPricedReason(), row.contingencyPercent(), row.shippingFeeCharged(),
                row.vehicleCost(), row.vehicleBudget(), row.distanceFee(), row.margin(), row.marginPercent(),
                row.batches().stream().map(b -> new FreightPnlReportResponse.Batch(b.batchNo(), b.charged(),
                        b.vehicleCost(), b.vehicleBudget(), b.distanceFee(), b.margin())).toList(),
                row.customerId(), customer == null ? null : customer.code(),
                customer == null ? null : customer.fullName(), row.contractSignedOn());
    }
}
