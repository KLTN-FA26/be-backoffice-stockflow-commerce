package com.stockflow.reporting.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.export.ExportResponses;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.reporting.internal.controller.dto.AccountingHomeResponse;
import com.stockflow.reporting.internal.service.AccountingReportService;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.UUID;

/**
 * K6/K7 read-only accountant reports, behind {@code reporting-accounting} READ (JSON) and EXPORT (xlsx), scope ALL:
 * the accountant and the Sales Manager (V20270318005400, owner decision 2026-12-05). Not the receivables resource,
 * which Sales staff hold for the receivables screen and must not stretch to every customer's ledger. Date ranges are inclusive business dates, default month-to-date, maximum 366 days and never after today.
 * Existing sales dashboard endpoints remain available to their current callers.
 */
@RestController
@RequestMapping("/api/v1/reports/accounting")
@PermissionResource(
        code = ReportingResources.ACCOUNTING,
        group = "Reports",
        label = "Accounting reports",
        route = "/reports/accounting",
        apiPath = "/api/v1/reports/accounting",
        actions = {Action.VIEW_PAGE, Action.READ, Action.EXPORT})
class AccountingReportController {
    private final AccountingReportService reports;

    AccountingReportController(AccountingReportService reports) { this.reports = reports; }

    @GetMapping("/home")
    @Operation(summary = "Cash-flow home: collections, forecast, nested due counts, receivables buckets and DSO")
    @RequiresPermission(resource = ReportingResources.ACCOUNTING, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<AccountingHomeResponse> home(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        AccountingReportService.Home home = reports.home(from, to);
        return ApiResponse.ok(new AccountingHomeResponse(home.from(), home.to(), home.asOf(), home.cashFlow(),
                home.overdueBuckets().stream().map(ReceivablesReportController::toTotals).toList(), home.notes()));
    }

    @GetMapping("/receipts-book")
    @Operation(summary = "Receipts book ordered by received date, reference and id; totals exclude voids")
    @RequiresPermission(resource = ReportingResources.ACCOUNTING, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<AccountingReportService.ReceiptsBook> receipts(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) UUID customerId, @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(reports.receipts(from, to, customerId, status, page, size));
    }

    @GetMapping("/receipts-book/export")
    @Operation(summary = "Same receipts filter and order as JSON, all rows and recorded totals per currency as XLSX")
    @RequiresPermission(resource = ReportingResources.ACCOUNTING, action = Action.EXPORT, scope = DataScope.ALL)
    public ResponseEntity<byte[]> receiptsExport(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) UUID customerId, @RequestParam(required = false) String status) {
        return ExportResponses.xlsx(reports.receiptsExport(from, to, customerId, status));
    }

    @GetMapping("/customer-ledger")
    @Operation(summary = "One customer's K3 debt movements, opening/closing, running balances and history limitations")
    @RequiresPermission(resource = ReportingResources.ACCOUNTING, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<AccountingReportService.LedgerReport> ledger(
            @RequestParam UUID customerId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(reports.ledger(customerId, from, to, page, size));
    }

    @GetMapping("/customer-ledger/export")
    @Operation(summary = "Customer ledger as XLSX, same ordered movements, opening/closing and undated evidence")
    @RequiresPermission(resource = ReportingResources.ACCOUNTING, action = Action.EXPORT, scope = DataScope.ALL)
    public ResponseEntity<byte[]> ledgerExport(
            @RequestParam UUID customerId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return ExportResponses.xlsx(reports.ledgerExport(customerId, from, to));
    }

    @GetMapping("/ageing")
    @Operation(summary = "Today's receivables buckets and K3 total owed; same computation and order as receivables")
    @RequiresPermission(resource = ReportingResources.ACCOUNTING, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<AccountingReportService.AgeingReport> ageing(
            @RequestParam(required = false) UUID customerId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(reports.ageing(customerId, page, size));
    }

    @GetMapping("/ageing/export")
    @Operation(summary = "Same ageing filter, columns and order as JSON, with totals per currency as XLSX")
    @RequiresPermission(resource = ReportingResources.ACCOUNTING, action = Action.EXPORT, scope = DataScope.ALL)
    public ResponseEntity<byte[]> ageingExport(@RequestParam(required = false) UUID customerId) {
        return ExportResponses.xlsx(reports.ageingExport(customerId));
    }
}
