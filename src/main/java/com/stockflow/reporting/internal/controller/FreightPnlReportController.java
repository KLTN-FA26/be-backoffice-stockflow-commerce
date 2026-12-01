package com.stockflow.reporting.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.reporting.internal.controller.dto.FreightPnlResponse;
import com.stockflow.reporting.internal.domain.FreightPnl;
import com.stockflow.reporting.internal.service.FreightPnlReportService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.UUID;

/**
 * The freight P&L (VC-15; HOP-DONG-API §3.5, O-16, O-17): the shipping fee charged against the vehicles booked, per
 * order, for the Sales Manager, the accountant and the administrator ({@code reporting-freight-pnl:READ}). The
 * resource is declared by {@code FreightPnlReportResourceDeclaration}, so that the catalog knew the code before this
 * controller existed; this class only guards its handler with it.
 */
@RestController
@RequestMapping("/api/v1/reports/freight-pnl")
@Tag(name = "Freight P&L report", description = "Shipping fee charged against the vehicles booked, per order (VC-15)")
class FreightPnlReportController {

    private static final String FROM = "First day, inclusive, ISO date. Default: 29 days before 'to'";
    private static final String TO = "Last day, inclusive, ISO date. Default: today (Asia/Ho_Chi_Minh)";
    private static final String CUSTOMER = "One customer's orders; 404 CUSTOMER_NOT_FOUND for an unknown one. The "
            + "cost is still the order's share of each whole load";
    private static final String SORT = "margin (default, ascending: worst first), feeAllocated, cost or orderNumber, "
            + "with ,asc or ,desc";

    private final FreightPnlReportService reports;

    FreightPnlReportController(FreightPnlReportService reports) {
        this.reports = reports;
    }

    @GetMapping
    @Operation(summary = "Shipping fee against the vehicles booked, per order, over the loads dispatched in a period",
            description = "Needs reporting-freight-pnl:READ. Business days in Asia/Ho_Chi_Minh, at most 366 (400 "
                    + "VALIDATION_FAILED otherwise); a load counts on the day it was dispatched. Only DISPATCHED loads; "
                    + "one booked before the price was recorded is counted in unpricedLoads and adds no cost. fee = the "
                    + "SHIPPING_FEE line excluding VAT less waivers; feeAllocated = fee x the order's cartons that left "
                    + "in the period over all its cartons, weighed by budget per carton; cost = booked price x the "
                    + "order's share of the load by volume (by count when a carton has no size). Amounts are whole "
                    + "VND excluding VAT; totals cover every row, not only the page.")
    @RequiresPermission(resource = ReportingResources.FREIGHT_PNL, action = Action.READ)
    public ApiResponse<FreightPnlResponse> report(
            @Parameter(description = FROM) @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @Parameter(description = TO) @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @Parameter(description = CUSTOMER) @RequestParam(required = false) UUID customerId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @Parameter(description = SORT) @RequestParam(required = false) String sort) {
        var report = reports.report(from, to, customerId, page, size == null ? Pages.DEFAULT_PAGE_SIZE : size, sort);
        FreightPnl.Totals t = report.totals();
        return ApiResponse.ok(new FreightPnlResponse(report.from(), report.to(),
                new FreightPnlResponse.Totals(t.orders(), t.loads(), t.unpricedLoads(), t.feeAllocated(), t.cost(),
                        t.margin(), t.marginPercent(), t.priceUnavailableLoads()),
                report.rows().map(FreightPnlReportController::toRow)));
    }

    private static FreightPnlResponse.Row toRow(FreightPnlReportService.Row row) {
        FreightPnl.Row f = row.figures();
        return new FreightPnlResponse.Row(f.orderId(), row.orderNumber(), row.customerId(), row.customerName(),
                f.fee(), f.feeAllocated(), f.cost(), f.margin(), f.marginPercent(), f.loads(), f.cartons(),
                f.unpricedLoads(), f.weightBasis().name(), f.shareBasis().name(), f.priceUnavailableLoads());
    }
}
