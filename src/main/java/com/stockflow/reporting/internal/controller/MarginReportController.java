package com.stockflow.reporting.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.export.ExportResponses;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.api.QuoteMargins;
import com.stockflow.order.api.QuoteMargins.Basis;
import com.stockflow.order.api.QuoteMargins.Zone;
import com.stockflow.reporting.internal.controller.dto.MarginReportResponses;
import com.stockflow.reporting.internal.service.MarginReportService;
import com.stockflow.reporting.internal.service.MarginReportService.Names;
import com.stockflow.reporting.internal.service.MarginReportService.Query;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The margin report (ADR-0021; THIET-KE k.7): the margins quotes were sent at and orders sold at, against the cost and
 * band each price break was sent with, and who approved what went below the floor or the cost, and why.
 * {@code reporting-margins:READ}: the Sales Manager's, the Accountant's and the administrator's, never Sales staff's
 * (LUONG-NGHIEP-VU 6) - the costs are not theirs to see. Scope ALL: margins are the business's, not a warehouse's.
 *
 * <p>The export takes {@code :READ} too: the resource has no EXPORT action and every holder of the report may take the
 * file; it is audited as an export.</p>
 */
@RestController
@RequestMapping("/api/v1/reports/margins")
@Tag(name = "Margin report", description = "Margins of sent quotes and sold orders from the band snapshot (k.7)")
@PermissionResource(
        code = ReportingResources.MARGINS,
        group = "Reports",
        label = "Margin report",
        route = "/reports/margins",
        apiPath = "/api/v1/reports/margins",
        actions = {Action.VIEW_PAGE, Action.READ})
class MarginReportController {

    private static final String FROM = "First day, inclusive (Asia/Ho_Chi_Minh); default 29 days before 'to'";
    private static final String TO = "Last day, inclusive; default today. At most 366 days, else 400 VALIDATION_FAILED";
    private static final String SALES = "The quote's salesperson (fixed when it was drawn up)";
    private static final String TYPE = "Only the lines of this print product type (as banded), and the rows with one";
    private static final String ZONE = "Only the rows with a price break shown in this zone";
    private static final String BELOW_COST = "Only the rows with a price break shown below cost";
    private static final String BASIS = "quotes (sent in the period) or orders (converted in the period)";
    private static final String FIGURES = " Amounts in whole VND from the band snapshot taken at sending: a cost or "
            + "margin policy changed later moves nothing. Every fact is dated by its own event, so a closed period "
            + "never moves. marginOnCostPercent = (price - cost) x 100 / cost, 2 decimals, half up, from summed amounts "
            + "(absent when the cost is 0) - the base of the policy's minimum and target.";

    private final MarginReportService reports;

    MarginReportController(MarginReportService reports) {
        this.reports = reports;
    }

    @GetMapping("/quotes")
    @Operation(summary = "Quotes sent in the period with the margin of every price break",
            description = "Needs reporting-margins:READ. A quote not a draft any more whose send falls in the period, "
                    + "one row per quote (kind STANDARD or SUPPLEMENT); each banded line at the break its cartons fall "
                    + "in, with every break offered, and the approval of a break below the floor; a supplement adds a "
                    + "reversal of each line it changes or removes. A quote reopened or withdrawn after sending is a "
                    + "draft again with its bands cleared: not listed until it is sent again." + FIGURES)
    @RequiresPermission(resource = ReportingResources.MARGINS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<MarginReportResponses.RowsReport> quotes(
            @Parameter(description = FROM) @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @Parameter(description = TO) @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @Parameter(description = SALES) @RequestParam(required = false) UUID salesUserId,
            @RequestParam(required = false) UUID customerId,
            @Parameter(description = TYPE) @RequestParam(required = false) UUID printProductTypeId,
            @Parameter(description = ZONE) @RequestParam(required = false) Zone zone,
            @Parameter(description = BELOW_COST) @RequestParam(defaultValue = "false") boolean belowCostOnly,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(rows(new Query(Basis.QUOTES, from, to, salesUserId, customerId, printProductTypeId,
                zone, belowCostOnly), page, size));
    }

    @GetMapping("/orders")
    @Operation(summary = "Deals sold in the period: quotes converted and plates the company bore",
            description = "Needs reporting-margins:READ. One row per event, each dated by itself: a standard quote "
                    + "converted into an order not cancelled (kind STANDARD), a supplement applied to it (SUPPLEMENT: "
                    + "its changes plus reversals of the lines it replaces or removes), a company-borne plate set made "
                    + "for it (PLATE, plateCostBorneByCompany). Lines at the accepted price against the band of the "
                    + "break sold." + FIGURES)
    @RequiresPermission(resource = ReportingResources.MARGINS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<MarginReportResponses.RowsReport> orders(
            @Parameter(description = FROM) @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @Parameter(description = TO) @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @Parameter(description = SALES) @RequestParam(required = false) UUID salesUserId,
            @RequestParam(required = false) UUID customerId,
            @Parameter(description = TYPE) @RequestParam(required = false) UUID printProductTypeId,
            @Parameter(description = ZONE) @RequestParam(required = false) Zone zone,
            @Parameter(description = BELOW_COST) @RequestParam(defaultValue = "false") boolean belowCostOnly,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(rows(new Query(Basis.ORDERS, from, to, salesUserId, customerId, printProductTypeId,
                zone, belowCostOnly), page, size));
    }

    @GetMapping("/summary")
    @Operation(summary = "Totals of every row of the filter: by zone, by salesperson, by print product type",
            description = "Needs reporting-margins:READ. Same filters as the list of the basis; the total equals the "
                    + "rows added up. Groups sorted by revenue, most first." + FIGURES)
    @RequiresPermission(resource = ReportingResources.MARGINS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<MarginReportResponses.Summary> summary(
            @Parameter(description = BASIS) @RequestParam(defaultValue = "QUOTES") Basis basis,
            @Parameter(description = FROM) @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @Parameter(description = TO) @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @Parameter(description = SALES) @RequestParam(required = false) UUID salesUserId,
            @RequestParam(required = false) UUID customerId,
            @Parameter(description = TYPE) @RequestParam(required = false) UUID printProductTypeId,
            @Parameter(description = ZONE) @RequestParam(required = false) Zone zone,
            @Parameter(description = BELOW_COST) @RequestParam(defaultValue = "false") boolean belowCostOnly,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        MarginReportService.SummaryView view = reports.summary(new Query(basis, from, to, salesUserId, customerId,
                printProductTypeId, zone, belowCostOnly));
        QuoteMargins.Summary s = view.summary();
        Names names = view.names();
        List<MarginReportResponses.ZoneFigures> byZone = s.byZone().entrySet().stream()
                .map(e -> new MarginReportResponses.ZoneFigures(e.getKey().name(), figures(e.getValue()))).toList();
        List<MarginReportResponses.ZoneTiers> tiersByZone = s.tiersByZone().entrySet().stream()
                .map(e -> new MarginReportResponses.ZoneTiers(e.getKey().name(), e.getValue().lines(),
                        e.getValue().rows())).toList();
        List<MarginReportResponses.SalesFigures> bySales = MarginReportService.byRevenue(s.bySalesUser(), names::user)
                .stream().map(e -> new MarginReportResponses.SalesFigures(e.getKey(), names.user(e.getKey()),
                        figures(e.getValue()))).toList();
        List<MarginReportResponses.TypeFigures> byType = MarginReportService.byRevenue(s.byProductType(), names::type)
                .stream().map(e -> new MarginReportResponses.TypeFigures(e.getKey(), names.type(e.getKey()),
                        figures(e.getValue()))).toList();
        return ApiResponse.ok(new MarginReportResponses.Summary(basis.name(), view.period().from(),
                view.period().to(), figures(s.total()), byZone, tiersByZone, bySales, byType,
                s.plateCostBorneByCompany()));
    }

    @GetMapping("/quotes/export")
    @Operation(summary = "The quotes of the period as XLSX: a sheet of lines ending on the total, a sheet of breaks",
            description = "Needs reporting-margins:READ. Same filters as the list. 422 EXPORT_TOO_LARGE past 50,000 "
                    + "rows. Audited as an export.")
    @RequiresPermission(resource = ReportingResources.MARGINS, action = Action.READ, scope = DataScope.ALL)
    public ResponseEntity<byte[]> exportQuotes(
            @Parameter(description = FROM) @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @Parameter(description = TO) @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @Parameter(description = SALES) @RequestParam(required = false) UUID salesUserId,
            @RequestParam(required = false) UUID customerId,
            @Parameter(description = TYPE) @RequestParam(required = false) UUID printProductTypeId,
            @Parameter(description = ZONE) @RequestParam(required = false) Zone zone,
            @Parameter(description = BELOW_COST) @RequestParam(defaultValue = "false") boolean belowCostOnly,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ExportResponses.xlsx(reports.export(new Query(Basis.QUOTES, from, to, salesUserId, customerId,
                printProductTypeId, zone, belowCostOnly)));
    }

    @GetMapping("/orders/export")
    @Operation(summary = "The deals of the period as XLSX, with the plate cost borne by the company",
            description = "Needs reporting-margins:READ. Same filters as the list. 422 EXPORT_TOO_LARGE past 50,000 "
                    + "rows. Audited as an export.")
    @RequiresPermission(resource = ReportingResources.MARGINS, action = Action.READ, scope = DataScope.ALL)
    public ResponseEntity<byte[]> exportOrders(
            @Parameter(description = FROM) @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @Parameter(description = TO) @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @Parameter(description = SALES) @RequestParam(required = false) UUID salesUserId,
            @RequestParam(required = false) UUID customerId,
            @Parameter(description = TYPE) @RequestParam(required = false) UUID printProductTypeId,
            @Parameter(description = ZONE) @RequestParam(required = false) Zone zone,
            @Parameter(description = BELOW_COST) @RequestParam(defaultValue = "false") boolean belowCostOnly,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ExportResponses.xlsx(reports.export(new Query(Basis.ORDERS, from, to, salesUserId, customerId,
                printProductTypeId, zone, belowCostOnly)));
    }

    // ---- mapping ----------------------------------------------------------------------------------------------------

    private MarginReportResponses.RowsReport rows(Query query, int page, Integer size) {
        MarginReportService.RowsPage report = reports.rows(query, page, size == null ? Pages.DEFAULT_PAGE_SIZE : size);
        Names names = report.names();
        return new MarginReportResponses.RowsReport(query.basis().name(), report.period().from(),
                report.period().to(), report.rows().map(row -> row(row, names)));
    }

    private static MarginReportResponses.Row row(QuoteMargins.Row row, Names names) {
        return new MarginReportResponses.Row(row.rowId(), row.kind().name(), row.rowAt(), row.quoteId(),
                row.quoteNumber(), row.revision(), row.quoteStatus(), row.customerId(), names.customer(row.customerId()),
                row.salesUserId(), names.user(row.salesUserId()), row.sentAt(), row.orderId(), row.orderNumber(),
                row.orderStatus(), row.convertedAt(), row.belowCost(), figures(row.totals()),
                row.lines().stream().map(l -> line(l, names)).toList(),
                row.reviews().stream().map(r -> new MarginReportResponses.Review(r.reviewId(), r.outcome(),
                        r.submittedBy(), names.user(r.submittedBy()), r.submittedAt(), r.decidedBy(),
                        names.user(r.decidedBy()), r.decidedAt(), r.belowCost(), r.reason())).toList(),
                row.plateSetId(), row.plateCostBorneByCompany());
    }

    private static MarginReportResponses.Line line(QuoteMargins.Line line, Names names) {
        QuoteMargins.Figures figures = line.figures();
        return new MarginReportResponses.Line(line.quoteId(), line.quoteNumber(), line.lineNo(), line.sku(),
                line.role(), line.printProductTypeId(), names.type(line.printProductTypeId()), line.cartons(),
                line.unitsPerCarton(), line.units(), line.unitPrice(), line.unitCost(), line.zone().name(),
                line.reversal(), figures.revenue(), figures.cost(), figures.marginAmount(),
                figures.marginOnCostPercent(),
                line.tiers().stream().map(t -> new MarginReportResponses.Tier(t.minCartons(), t.unitPrice(),
                        t.unitCost(), t.floorUnitPrice(), t.suggestedUnitPrice(), t.minMarkupPercent(),
                        t.targetMarkupPercent(), t.layer(), t.zone().name(), t.applied(), t.marginAmount(),
                        t.marginOnCostPercent(), t.approval() == null ? null : new MarginReportResponses.Approval(
                        t.approval().approvedBy(), names.user(t.approval().approvedBy()), t.approval().approvedAt(),
                        t.approval().reason()))).toList());
    }

    private static MarginReportResponses.Figures figures(QuoteMargins.Figures f) {
        return new MarginReportResponses.Figures(f.rows(), f.lines(), f.revenue(), f.cost(), f.marginAmount(),
                f.marginOnCostPercent());
    }
}
