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
import com.stockflow.payment.api.FinanceFigures;
import com.stockflow.payment.api.FinanceFigures.InstallmentSet;
import com.stockflow.reporting.internal.controller.dto.FinanceReportResponses;
import com.stockflow.reporting.internal.service.FinanceReportService;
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
 * The accountant's finance screens (owner decision 2026-12-05, "Duyệt màn tài chính"): the overview of a period, the
 * rows behind each installment figure, the vehicles handed over and the contracts signed. {@code reporting-finance:READ},
 * the accountant's and the administrator's (seeded by V20270318004100), and the Sales Manager's (V20270325000400, owner
 * decision 2026-12-05). Scope ALL: the money is the business's.
 *
 * <p>Every figure here has its rows one click away, read with the figure's own predicate: the installment figures
 * through {@code /installments?set=}, the vehicle cost through {@code /vehicle-costs}; receipts, bank transactions and
 * e-invoices through their own lists ({@code /payment-receipts}, {@code /bank-transactions}, {@code /einvoices}) with
 * the matching filter.</p>
 */
@RestController
@RequestMapping("/api/v1/reports/finance")
@Tag(name = "Finance report", description = "The accountant's finance overview and the rows behind each figure")
@PermissionResource(
        code = ReportingResources.FINANCE,
        group = "Reports",
        label = "Finance overview",
        route = "/reports/finance",
        apiPath = "/api/v1/reports/finance",
        actions = {Action.VIEW_PAGE, Action.READ})
class FinanceReportController {

    private static final String PERIOD = "Asia/Ho_Chi_Minh days, both inclusive, at most 366; 400 VALIDATION_FAILED "
            + "for a missing end, an end before the start or a longer period";

    private final FinanceReportService reports;

    FinanceReportController(FinanceReportService reports) {
        this.reports = reports;
    }

    @GetMapping("/overview")
    @Operation(summary = "The finance overview of a period",
            description = "Needs reporting-finance:READ. received, receivedByDay, revenue, einvoices.issued and "
                    + "issuedLate, vehicleCost and dso.raised are of the period; every installment figure, unmatched, "
                    + "stuck, rejected and signatureInvalid are as of now. dso.days is open over raised, for a period "
                    + "ending today only. " + PERIOD)
    @RequiresPermission(resource = ReportingResources.FINANCE, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<FinanceReportResponses.Overview> overview(
            @Parameter(description = "First day") @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @Parameter(description = "Last day, inclusive") @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        var o = reports.overview(from, to);
        var aging = o.aging();
        return ApiResponse.ok(new FinanceReportResponses.Overview(o.asOf(), o.from(), o.to(), "VND",
                figure(o.overdue()),
                new FinanceReportResponses.DueSoon(o.dueSoon().amount(), o.dueSoon().items(),
                        o.dueSoon().customers(), FinanceFigures.DUE_SOON_DAYS),
                figure(o.open()), figure(o.overdueReceivable()),
                new FinanceReportResponses.Aging(aging.get(InstallmentSet.NOT_YET_DUE).amount(),
                        aging.get(InstallmentSet.OVERDUE_1_30).amount(), aging.get(InstallmentSet.OVERDUE_31_60).amount(),
                        aging.get(InstallmentSet.OVERDUE_61_90).amount(),
                        aging.get(InstallmentSet.OVERDUE_OVER_90).amount()),
                new FinanceReportResponses.MoneyCount(o.unmatched().amount(), o.unmatched().count()),
                new FinanceReportResponses.MoneyCount(o.received().amount(), o.received().count()),
                o.receivedByDay().stream().map(d -> new FinanceReportResponses.Day(d.day(), d.amount(), d.count()))
                        .toList(),
                new FinanceReportResponses.Revenue(o.einvoices().revenueExcludingTax(), o.einvoices().issued()),
                new FinanceReportResponses.EInvoices(o.einvoices().issued(), o.einvoices().stuck(),
                        o.einvoices().stuckSince(), o.einvoices().rejected(), o.einvoices().issuedLate(),
                        o.einvoices().signatureInvalid()),
                new FinanceReportResponses.VehicleCost(o.vehicleCost().amount(), o.vehicleCost().trips()),
                new FinanceReportResponses.DueSoon(o.dueNext30().amount(), o.dueNext30().items(),
                        o.dueNext30().customers(), FinanceFigures.EXPECTED_DAYS),
                figure(o.dueOrOverdue()),
                new FinanceReportResponses.Dso(o.dso(), new FinanceReportResponses.MoneyCount(o.raised().amount(),
                        o.raised().count()), java.time.temporal.ChronoUnit.DAYS.between(o.from(), o.to()) + 1)));
    }

    @GetMapping("/installments")
    @Operation(summary = "The open installments behind one figure, as of now",
            description = "Needs reporting-finance:READ. set: OPEN, OVERDUE, DUE_SOON, DUE_30, DUE_OR_OVERDUE, "
                    + "OVERDUE_RECEIVABLE or an aging "
                    + "bucket (NOT_YET_DUE, OVERDUE_1_30, OVERDUE_31_60, OVERDUE_61_90, OVERDUE_OVER_90): the same "
                    + "predicate as the overview's figure, so totals equal it (for the same customer/contract filter). "
                    + "The rows touched last first by default.")
    @RequiresPermission(resource = ReportingResources.FINANCE, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<FinanceReportResponses.Installments> installments(
            @RequestParam(required = false) InstallmentSet set,
            @RequestParam(required = false) UUID customerId,
            @RequestParam(required = false) UUID contractId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @Parameter(description = "lastModifiedAt (default, newest first), dueDate, outstanding or daysOverdue, "
                    + "with ,asc or ,desc") @RequestParam(required = false) String sort,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        var found = reports.installments(set, customerId, contractId, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size, sort);
        return ApiResponse.ok(new FinanceReportResponses.Installments(found.rows().map(r -> {
            var i = r.item();
            return new FinanceReportResponses.InstallmentRow(i.id(), i.customerId(), r.customerName(), i.contractId(),
                    i.contractNumber(), i.orderId(), i.orderNumber(), i.name(), i.milestone(), i.status(),
                    i.amount(), i.outstanding(), i.dueDate(), i.daysOverdue(), i.blocksHandover(),
                    i.lastModifiedAt());
        }), figure(found.totals())));
    }

    @GetMapping("/vehicle-costs")
    @Operation(summary = "The vehicles handed over in a period and their agreed prices",
            description = "Needs reporting-finance:READ. A load counts on the day it was handed over, its delivery "
                    + "failed or not; a load cancelled before the handover does not. The last handed over first. "
                    + PERIOD)
    @RequiresPermission(resource = ReportingResources.FINANCE, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<FinanceReportResponses.Trips> vehicleCosts(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        var found = reports.vehicleCosts(from, to, page, size == null ? Pages.DEFAULT_PAGE_SIZE : size);
        return ApiResponse.ok(new FinanceReportResponses.Trips(found.rows().map(r -> {
            var t = r.trip();
            return new FinanceReportResponses.Trip(t.loadId(), t.code(), t.dispatchedAt(), t.vehiclePlate(),
                    t.driverName(), t.driverPhone(), t.price(), t.result(), r.orders().stream()
                    .map(o -> new FinanceReportResponses.TripOrder(o.orderId(), o.orderNumber(), o.customerId(),
                            o.customerName())).toList());
        }), new FinanceReportResponses.VehicleCost(found.totals().amount(), found.totals().trips())));
    }

    @GetMapping("/contracts")
    @Operation(summary = "The contracts signed in a period and where their money stands now",
            description = "Needs reporting-finance:READ. value = the payment plan's installments added up (the total "
                    + "with tax as signed); paid = paid on them; owed = what the open ones still owe; overdue is part of "
                    + "owed; notYetDue = owed - overdue; reduced = value - paid - owed (closures, returns, "
                    + "cancellations). Totals cover every contract of the filter. " + PERIOD)
    @RequiresPermission(resource = ReportingResources.FINANCE, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<FinanceReportResponses.Contracts> contracts(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) UUID customerId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @Parameter(description = "signedOn (default, the last signed first), value, owed or overdue, with ,asc or "
                    + ",desc") @RequestParam(required = false) String sort,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        var found = reports.contracts(from, to, customerId, page, size == null ? Pages.DEFAULT_PAGE_SIZE : size,
                sort);
        var t = found.totals();
        return ApiResponse.ok(new FinanceReportResponses.Contracts(found.rows().map(r -> {
            var c = r.contract();
            return new FinanceReportResponses.ContractRow(c.contractId(), c.contractNumber(), c.orderId(),
                    c.orderNumber(), c.customerId(), r.customerName(), c.signedOn(), c.status(), "VND", r.value(),
                    r.paid(), r.owed(), r.overdue(), r.notYetDue(), r.reduced());
        }), new FinanceReportResponses.ContractTotals(t.contracts(), t.value(), t.paid(), t.owed(), t.overdue(),
                t.notYetDue(), t.reduced())));
    }

    private static FinanceReportResponses.Figure figure(FinanceReportService.Figure f) {
        return new FinanceReportResponses.Figure(f.amount(), f.items(), f.customers());
    }
}
