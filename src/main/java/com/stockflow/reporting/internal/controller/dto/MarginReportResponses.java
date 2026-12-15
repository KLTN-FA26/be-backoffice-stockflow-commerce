package com.stockflow.reporting.internal.controller.dto;

import com.stockflow.common.api.PageResponse;
import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The wire types of the margin report (THIET-KE k.7). Amounts in whole VND; every figure is the band a price break was
 * sent with, never today's cost. Margin percent = (price - cost) x 100 / price, two decimals, half up, worked out from
 * the summed amounts for a line, a row or a group; null where the price is 0.
 */
public final class MarginReportResponses {

    private MarginReportResponses() {
    }

    @Schema(name = "MarginFigures", description = "Amounts added up: revenue at the price sold, cost at the cost when "
            + "sent, and the margin; rows and lines count what makes them")
    public record Figures(long rows, long lines, BigDecimal revenue, BigDecimal cost, BigDecimal marginAmount,
                          BigDecimal marginPercent) {
    }

    @Schema(name = "MarginApproval", description = "Who approved a price below the floor (or below cost), when, and "
            + "why")
    public record Approval(UUID approvedBy, String approvedByName, Instant approvedAt, String reason) {
    }

    @Schema(name = "MarginTier", description = "One price break as sent, per unit. applied = the break the line is "
            + "sold at")
    public record Tier(int minCartons, BigDecimal unitPrice, BigDecimal unitCost, BigDecimal floorUnitPrice,
                       BigDecimal suggestedUnitPrice, BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent,
                       String layer, String zone, boolean applied, BigDecimal marginAmount, BigDecimal marginPercent,
                       Approval approval) {
    }

    @Schema(name = "MarginLine", description = "One banded line at the price it is sold at: the applied break's price "
            + "on a quote, the accepted price on an order. quotes: every break offered; orders: the break sold")
    public record Line(UUID quoteId, String quoteNumber, int lineNo, String sku, String role, UUID printProductTypeId,
                       String productTypeName, int cartons, int unitsPerCarton, long units, BigDecimal unitPrice,
                       BigDecimal unitCost, String zone, BigDecimal revenue, BigDecimal cost, BigDecimal marginAmount,
                       BigDecimal marginPercent, List<Tier> tiers) {
    }

    @Schema(name = "MarginReview", description = "A price review of the revision reported, any outcome")
    public record Review(UUID reviewId, String outcome, UUID submittedBy, String submittedByName, Instant submittedAt,
                         UUID decidedBy, String decidedByName, Instant decidedAt, boolean belowCost, String reason) {
    }

    @Schema(name = "MarginRow", description = "A quote sent (quotes; rowId = quoteId) or an order sold (orders; rowId "
            + "= orderId, quote* = its standard quote). plateCostBorneByCompany: orders only, null on quotes")
    public record Row(UUID rowId, Instant rowAt, UUID quoteId, String quoteNumber, int revision, String quoteStatus,
                      String quoteKind, UUID customerId, String customerName, UUID salesUserId, String salesName,
                      Instant sentAt, UUID orderId, String orderNumber, String orderStatus, Instant convertedAt,
                      boolean belowCost, Figures totals, List<Line> lines, List<Review> reviews,
                      BigDecimal plateCostBorneByCompany) {
    }

    @Schema(name = "MarginRowsReport", description = "A page of rows of the period (Asia/Ho_Chi_Minh days, both ends "
            + "included), the last first")
    public record RowsReport(String basis, LocalDate from, LocalDate to, PageResponse<Row> rows) {
    }

    @Schema(name = "MarginZoneFigures", description = "The lines sold in a zone")
    public record ZoneFigures(String zone, Figures figures) {
    }

    @Schema(name = "MarginZoneTiers", description = "How many price breaks shown fall in a zone (quotes: every break "
            + "offered; orders: the break sold), and in how many rows")
    public record ZoneTiers(String zone, long tiers, long rows) {
    }

    @Schema(name = "MarginSalesFigures", description = "The lines of a salesperson's quotes (salesUserId null: none)")
    public record SalesFigures(UUID salesUserId, String salesName, Figures figures) {
    }

    @Schema(name = "MarginTypeFigures", description = "The lines of a print product type (id null: none)")
    public record TypeFigures(UUID printProductTypeId, String productTypeName, Figures figures) {
    }

    @Schema(name = "MarginSummary", description = "The figures of every row of the filter, not of one page; the "
            + "total equals the rows added up")
    public record Summary(String basis, LocalDate from, LocalDate to, Figures total, List<ZoneFigures> byZone,
                          List<ZoneTiers> tiersByZone, List<SalesFigures> bySales, List<TypeFigures> byProductType,
                          BigDecimal plateCostBorneByCompany) {
    }
}
