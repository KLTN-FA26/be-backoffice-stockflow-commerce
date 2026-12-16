package com.stockflow.reporting.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.export.ExportFile;
import com.stockflow.common.export.ExportLabels;
import com.stockflow.common.export.XlsxTable;
import com.stockflow.common.export.XlsxTable.Column;
import com.stockflow.common.export.XlsxTable.Kind;
import com.stockflow.common.i18n.Messages;
import com.stockflow.customer.api.CustomerSummaries;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.QuoteMargins;
import com.stockflow.order.api.QuoteMargins.Basis;
import com.stockflow.order.api.QuoteMargins.Figures;
import com.stockflow.order.api.QuoteMargins.Line;
import com.stockflow.order.api.QuoteMargins.Row;
import com.stockflow.order.api.QuoteMargins.Tier;
import com.stockflow.order.api.QuoteMargins.Zone;
import com.stockflow.product.api.PrintProductTypeSummary;
import com.stockflow.product.api.PrintProductTypes;
import com.stockflow.reporting.internal.domain.ReportPeriod;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The margin report (ADR-0021; THIET-KE k.7; LUONG-NGHIEP-VU 6: the Sales Manager's and the Accountant's, never Sales
 * staff's): what quotes were sent at and orders sold at against the cost and band each price break was sent with, and
 * who approved what was sold below the floor or the cost, and why.
 *
 * <p>Nothing is worked out here: the figures are the order module's ({@link QuoteMargins}, read from the band snapshot,
 * so a cost or policy changed later moves none of them); this adds who the customers, salespeople, approvers and print
 * product types are, each asked of its owner once for the whole page ({@code customer :: api}, {@code identity :: api},
 * {@code product :: api}) - a page reads a fixed number of statements, whatever it holds.</p>
 *
 * <p>The period is of Asia/Ho_Chi_Minh days, both ends included, at most {@value ReportPeriod#MAX_DAYS} (as the
 * finance screens); none given, the last {@value ReportPeriod#DEFAULT_DAYS} days to today.</p>
 */
@Service
public class MarginReportService {

    /** What the screen asks for. */
    public record Query(Basis basis, LocalDate from, LocalDate to, UUID salesUserId, UUID customerId,
                        UUID printProductTypeId, Zone zone, boolean belowCostOnly) {
    }

    /** Who the ids of a page or a summary are: names by id; an id nobody knows is absent. */
    public record Names(Map<UUID, String> customers, Map<UUID, String> users, Map<UUID, PrintProductTypeSummary> types) {

        public String customer(UUID id) {
            return id == null ? null : customers.get(id);
        }

        public String user(UUID id) {
            return id == null ? null : users.get(id);
        }

        public String type(UUID id) {
            PrintProductTypeSummary type = id == null ? null : types.get(id);
            return type == null ? null : type.name();
        }
    }

    /** A page of rows with the names they need. */
    public record RowsPage(ReportPeriod period, PageResponse<Row> rows, Names names) {
    }

    /** The figures of a filter with the names they need. */
    public record SummaryView(ReportPeriod period, QuoteMargins.Summary summary, Names names) {
    }

    private final QuoteMargins margins;
    private final CustomerSummaries customers;
    private final IdentityService identity;
    private final PrintProductTypes types;
    private final Messages messages;
    private final Clock clock;

    MarginReportService(QuoteMargins margins, CustomerSummaries customers, IdentityService identity,
                        PrintProductTypes types, Messages messages, Clock clock) {
        this.margins = margins;
        this.customers = customers;
        this.identity = identity;
        this.types = types;
        this.messages = messages;
        this.clock = clock;
    }

    /** A page of rows, the last sent (orders: converted) first. */
    public RowsPage rows(Query query, int page, int size) {
        ReportPeriod period = period(query);
        PageResponse<Row> rows = margins.page(filter(query, period), page, size);
        return new RowsPage(period, rows, names(rows.items(), Set.of(), Set.of()));
    }

    /** The figures of every row of the filter. */
    public SummaryView summary(Query query) {
        ReportPeriod period = period(query);
        QuoteMargins.Summary summary = margins.summary(filter(query, period));
        Set<UUID> sales = new HashSet<>(summary.bySalesUser().keySet());
        sales.remove(null);
        Set<UUID> typeIds = new HashSet<>(summary.byProductType().keySet());
        typeIds.remove(null);
        return new SummaryView(period, summary, names(List.of(), sales, typeIds));
    }

    /**
     * The report as XLSX: a sheet of lines (each at the price it is sold at, with the approval of a price below the
     * floor; a reversal negative; a plate set the company bore its own line) ending on the total, and a sheet of the
     * price breaks shown. Its size is counted first ({@link QuoteMargins#size}): above {@value XlsxTable#MAX_ROWS} lines
     * or breaks it is refused ({@code EXPORT_TOO_LARGE}) before a single row is read. Audited as an EXPORT: it takes the
     * company's costs and margins out of the building.
     */
    @Auditable(action = AuditAction.EXPORT, resourceType = "margin-report",
            details = "{basis: #query.basis(), from: #query.from(), to: #query.to(), salesUserId: #query.salesUserId(), "
                    + "customerId: #query.customerId(), printProductTypeId: #query.printProductTypeId(), "
                    + "zone: #query.zone(), belowCostOnly: #query.belowCostOnly()}")
    public ExportFile export(Query query) {
        Instant now = clock.instant();
        ReportPeriod period = period(query);
        QuoteMargins.Filter filter = filter(query, period);
        QuoteMargins.Size size = margins.size(filter);
        if (size.lines() + size.plateRows() + 1 > XlsxTable.MAX_ROWS || size.tiers() > XlsxTable.MAX_ROWS) {
            throw new BusinessException(ErrorCode.EXPORT_TOO_LARGE, "The margin report would have %d lines and %d "
                    .formatted(size.lines() + size.plateRows() + 1, size.tiers()) + "price breaks, above "
                    + XlsxTable.MAX_ROWS).localized("refusal.export.tooLarge", XlsxTable.MAX_ROWS);
        }
        List<Row> rows = margins.all(filter, XlsxTable.MAX_ROWS);
        Names names = names(rows, Set.of(), Set.of());
        boolean orders = query.basis() == Basis.ORDERS;

        List<ExportLine> lines = new ArrayList<>();
        List<ExportTier> tiers = new ArrayList<>();
        Figures total = Figures.NONE;
        BigDecimal plateTotal = orders ? BigDecimal.ZERO : null;
        for (Row row : rows) {
            if (row.kind() == QuoteMargins.RowKind.PLATE) {
                lines.add(ExportLine.plate(row, names, label("kind.PLATE", "Plate set borne by the company")));
            }
            for (Line line : row.lines()) {
                Tier sold = line.tiers().stream().filter(Tier::applied).findFirst().orElseThrow();
                lines.add(new ExportLine(row, line, sold, names, line.reversal() ? label("reversal", "Taken back")
                        : null));
                for (Tier tier : line.tiers()) {
                    tiers.add(new ExportTier(row, line, tier, names));
                }
            }
            total = total.plus(row.totals());
            if (orders && row.plateCostBorneByCompany() != null) {
                plateTotal = plateTotal.add(row.plateCostBorneByCompany());
            }
        }
        lines.add(ExportLine.total(label("total", "Total"), total, plateTotal));

        List<String> parts = new ArrayList<>();
        parts.add(label(orders ? "filter.basis.orders" : "filter.basis.quotes",
                orders ? "orders converted from {0} to {1}" : "quotes sent from {0} to {1}",
                ExportLabels.day(period.from()), ExportLabels.day(period.to())));
        if (query.salesUserId() != null) {
            parts.add(label("filter.sales", "salesperson {0}", Objects.requireNonNullElse(
                    names(List.of(), Set.of(query.salesUserId()), Set.of()).user(query.salesUserId()),
                    query.salesUserId().toString())));
        }
        if (query.customerId() != null) {
            CustomerSummary named = customers.summariesOf(List.of(query.customerId())).get(query.customerId());
            parts.add(label("filter.customer", "customer {0}", named == null ? query.customerId().toString()
                    : named.fullName()));
        }
        if (query.printProductTypeId() != null) {
            String type = types.find(query.printProductTypeId()).map(PrintProductTypeSummary::name)
                    .orElse(query.printProductTypeId().toString());
            parts.add(label("filter.type", "print product type {0}", type));
        }
        if (query.zone() != null) {
            parts.add(label("filter.zone", "a price in zone {0}", zone(query.zone())));
        }
        if (query.belowCostOnly()) {
            parts.add(label("filter.below-cost", "sold below cost only"));
        }
        List<String> titles = List.of(label("title", "Margin report"), ExportLabels.filterLine(messages, parts),
                ExportLabels.exportedAt(messages, now));

        List<Column<ExportLine>> lineColumns = new ArrayList<>(List.of(
                new Column<>(label("column.quote", "Quote"), Kind.TEXT, ExportLine::quoteNumber),
                new Column<>(label("column.order", "Order"), Kind.TEXT, ExportLine::orderNumber),
                new Column<>(label("column.status", "Status"), Kind.TEXT, ExportLine::status),
                new Column<>(label("column.customer", "Customer"), Kind.TEXT, ExportLine::customer),
                new Column<>(label("column.sales", "Salesperson"), Kind.TEXT, ExportLine::sales),
                new Column<>(orders ? label("column.event-at", "Converted or made at") : label("column.sent-at",
                        "Sent at"), Kind.DATETIME, ExportLine::at),
                new Column<>(label("column.note", "Note"), Kind.TEXT, ExportLine::note),
                new Column<>(label("column.sku", "SKU"), Kind.TEXT, ExportLine::sku),
                new Column<>(label("column.type", "Print product type"), Kind.TEXT, ExportLine::type),
                new Column<>(label("column.cartons", "Cartons"), Kind.INTEGER, ExportLine::cartons),
                new Column<>(label("column.units", "Units"), Kind.INTEGER, ExportLine::units),
                new Column<>(label("column.unit-price", "Unit price"), Kind.MONEY, ExportLine::unitPrice),
                new Column<>(label("column.unit-cost", "Unit cost when sent"), Kind.MONEY, ExportLine::unitCost),
                new Column<>(label("column.zone", "Zone"), Kind.TEXT, ExportLine::zone),
                new Column<>(label("column.revenue", "Revenue"), Kind.MONEY, ExportLine::revenue),
                new Column<>(label("column.cost", "Cost"), Kind.MONEY, ExportLine::cost),
                new Column<>(label("column.margin", "Margin"), Kind.MONEY, ExportLine::margin),
                new Column<>(label("column.margin-on-cost", "Margin on cost %"), Kind.DECIMAL,
                        ExportLine::marginOnCostPercent),
                new Column<>(label("column.approved-by", "Approved below floor by"), Kind.TEXT,
                        ExportLine::approvedBy),
                new Column<>(label("column.approval-reason", "Approval reason"), Kind.TEXT,
                        ExportLine::approvalReason)));
        if (orders) {
            lineColumns.add(new Column<>(label("column.plate-cost", "Plate cost borne by the company"), Kind.MONEY,
                    ExportLine::plateCost));
        }
        List<Column<ExportTier>> tierColumns = List.of(
                new Column<>(label("column.quote", "Quote"), Kind.TEXT, ExportTier::quoteNumber),
                new Column<>(label("column.sku", "SKU"), Kind.TEXT, ExportTier::sku),
                new Column<>(label("column.min-cartons", "From cartons"), Kind.INTEGER, ExportTier::minCartons),
                new Column<>(label("column.applied", "Sold at this break"), Kind.TEXT, ExportTier::applied),
                new Column<>(label("column.unit-price", "Unit price"), Kind.MONEY, ExportTier::unitPrice),
                new Column<>(label("column.unit-cost", "Unit cost when sent"), Kind.MONEY, ExportTier::unitCost),
                new Column<>(label("column.floor", "Floor"), Kind.MONEY, ExportTier::floor),
                new Column<>(label("column.suggested", "Suggested"), Kind.MONEY, ExportTier::suggested),
                new Column<>(label("column.min-markup", "Minimum margin on cost %"), Kind.DECIMAL,
                        ExportTier::minMarkup),
                new Column<>(label("column.target-markup", "Target margin on cost %"), Kind.DECIMAL,
                        ExportTier::targetMarkup),
                new Column<>(label("column.layer", "Band from"), Kind.TEXT, ExportTier::layer),
                new Column<>(label("column.zone", "Zone"), Kind.TEXT, ExportTier::zone),
                new Column<>(label("column.unit-margin", "Margin per unit"), Kind.MONEY, ExportTier::margin),
                new Column<>(label("column.margin-on-cost", "Margin on cost %"), Kind.DECIMAL,
                        ExportTier::marginOnCostPercent),
                new Column<>(label("column.approved-by", "Approved below floor by"), Kind.TEXT,
                        ExportTier::approvedBy),
                new Column<>(label("column.approved-at", "Approved at"), Kind.DATETIME, ExportTier::approvedAt),
                new Column<>(label("column.approval-reason", "Approval reason"), Kind.TEXT,
                        ExportTier::approvalReason));
        byte[] content = XlsxTable.write(List.of(
                new XlsxTable.Sheet<>(label("sheet.lines", "Lines"), titles, lineColumns, lines),
                new XlsxTable.Sheet<>(label("sheet.tiers", "Price breaks"), titles, tierColumns, tiers)));
        return new ExportFile(ExportLabels.filename(orders ? "margin-orders" : "margin-quotes", now), content);
    }

    // ---- internals ----------------------------------------------------------------------------------------------------

    private ReportPeriod period(Query query) {
        return ReportPeriod.of(query.from(), query.to(), BusinessCalendar.date(clock.instant()));
    }

    private static QuoteMargins.Filter filter(Query query, ReportPeriod period) {
        return new QuoteMargins.Filter(query.basis(), period.from(), period.to(), query.salesUserId(),
                query.customerId(), query.printProductTypeId(), query.zone(), query.belowCostOnly());
    }

    /**
     * The names of the rows' customers, salespeople, reviewers and approvers, and print product types, plus
     * {@code moreUsers} and {@code moreTypes}: one call to each owner, none when it has nothing to name.
     */
    private Names names(Collection<Row> rows, Set<UUID> moreUsers, Set<UUID> moreTypes) {
        Set<UUID> customerIds = new HashSet<>();
        Set<UUID> userIds = new HashSet<>(moreUsers);
        Set<UUID> typeIds = new HashSet<>(moreTypes);
        for (Row row : rows) {
            customerIds.add(row.customerId());
            userIds.add(row.salesUserId());
            row.reviews().forEach(r -> {
                userIds.add(r.submittedBy());
                userIds.add(r.decidedBy());
            });
            for (Line line : row.lines()) {
                typeIds.add(line.printProductTypeId());
                line.tiers().forEach(t -> userIds.add(t.approval() == null ? null : t.approval().approvedBy()));
            }
        }
        customerIds.remove(null);
        userIds.remove(null);
        typeIds.remove(null);
        Map<UUID, String> customerNames = new HashMap<>();
        if (!customerIds.isEmpty()) {
            customers.summariesOf(customerIds).forEach((id, summary) -> customerNames.put(id, summary.fullName()));
        }
        Map<UUID, String> userNames = userIds.isEmpty() ? Map.of() : identity.displayNames(userIds);
        Map<UUID, PrintProductTypeSummary> typesById = new HashMap<>();
        if (!typeIds.isEmpty()) {
            types.all().stream().filter(t -> typeIds.contains(t.id())).forEach(t -> typesById.put(t.id(), t));
        }
        return new Names(customerNames, userNames, typesById);
    }

    private String zone(Zone zone) {
        return zone == null ? null : label("zone." + zone.name(), zone.name());
    }

    private String label(String key, String fallback, Object... arguments) {
        return messages.get("export.margins." + key, fallback, arguments);
    }

    /** One line of the lines sheet: a goods line, a plate set's line, or the total. */
    private record ExportLine(String quoteNumber, String orderNumber, String status, String customer, String sales,
                              Instant at, String note, String sku, String type, Integer cartons, Long units,
                              BigDecimal unitPrice, BigDecimal unitCost, String zone, BigDecimal revenue,
                              BigDecimal cost, BigDecimal margin, BigDecimal marginOnCostPercent, String approvedBy,
                              String approvalReason, BigDecimal plateCost) {

        ExportLine(Row row, Line line, Tier sold, Names names, String note) {
            this(line.quoteNumber(), row.orderNumber(), row.quoteStatus(), names.customer(row.customerId()),
                    names.user(row.salesUserId()), row.rowAt(), note, line.sku(),
                    names.type(line.printProductTypeId()), line.cartons(), line.units(), line.unitPrice(),
                    line.unitCost(), line.zone().name(), line.revenue(), line.cost(), line.figures().marginAmount(),
                    line.figures().marginOnCostPercent(),
                    sold.approval() == null ? null : names.user(sold.approval().approvedBy()),
                    sold.approval() == null ? null : sold.approval().reason(), null);
        }

        static ExportLine plate(Row row, Names names, String note) {
            return new ExportLine(row.quoteNumber(), row.orderNumber(), row.orderStatus(),
                    names.customer(row.customerId()), names.user(row.salesUserId()), row.rowAt(), note, null, null,
                    null, null, null, null, null, null, null, null, null, null, null, row.plateCostBorneByCompany());
        }

        static ExportLine total(String label, Figures total, BigDecimal plateCost) {
            return new ExportLine(label, null, null, null, null, null, null, null, null, null, null, null, null,
                    null, total.revenue(), total.cost(), total.marginAmount(), total.marginOnCostPercent(), null,
                    null, plateCost);
        }
    }

    /** One price break of the breaks sheet. */
    private record ExportTier(String quoteNumber, String sku, int minCartons, String applied, BigDecimal unitPrice,
                              BigDecimal unitCost, BigDecimal floor, BigDecimal suggested, BigDecimal minMarkup,
                              BigDecimal targetMarkup, String layer, String zone, BigDecimal margin,
                              BigDecimal marginOnCostPercent, String approvedBy, Instant approvedAt,
                              String approvalReason) {

        ExportTier(Row row, Line line, Tier tier, Names names) {
            this(line.quoteNumber(), line.sku(), tier.minCartons(), tier.applied() ? "x" : null, tier.unitPrice(),
                    tier.unitCost(), tier.floorUnitPrice(), tier.suggestedUnitPrice(), tier.minMarkupPercent(),
                    tier.targetMarkupPercent(), tier.layer(), tier.zone().name(), tier.marginAmount(),
                    tier.marginOnCostPercent(),
                    tier.approval() == null ? null : names.user(tier.approval().approvedBy()),
                    tier.approval() == null ? null : tier.approval().approvedAt(),
                    tier.approval() == null ? null : tier.approval().reason());
        }
    }

    /** Groups sorted for the screen: the most revenue first, then by name. */
    public static <K> List<Map.Entry<K, Figures>> byRevenue(Map<K, Figures> groups, java.util.function.Function<K,
            String> name) {
        List<Map.Entry<K, Figures>> sorted = new ArrayList<>(new LinkedHashMap<>(groups).entrySet());
        sorted.sort(Comparator.comparing((Map.Entry<K, Figures> e) -> e.getValue().revenue()).reversed()
                .thenComparing(e -> Objects.requireNonNullElse(name.apply(e.getKey()), "")));
        return sorted;
    }
}
