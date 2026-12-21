package com.stockflow.reporting.internal.controller.dto;

import com.stockflow.common.api.PageResponse;
import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The wire types of the margin report (THIET-KE k.7; QUYET-DINH-16-12 C2). Amounts in whole VND; every figure is the
 * band a price break was sent with, never today's cost. Every percent is ON COST: marginOnCostPercent = (price - cost)
 * x 100 / cost, two decimals, half up - the base of minMarkupPercent / targetMarkupPercent beside it, so a price at the
 * floor reads the minimum; for a line, a row or a group worked out from the summed amounts (total margin / total cost);
 * left out (null) where the cost is 0. A field that is null is left out of the JSON.
 */
public final class MarginReportResponses {

    private MarginReportResponses() {
    }

    @Schema(name = "MarginFigures", description = "Amounts added up: revenue at the price sold, cost at the cost when "
            + "sent, and the margin; rows = rows with goods lines, lines = every line shown (reversals included, "
            + "their amounts negative)")
    public record Figures(long rows, long lines, BigDecimal revenue, BigDecimal cost, BigDecimal marginAmount,
                          BigDecimal marginOnCostPercent) {
    }

    @Schema(name = "MarginApproval", description = "Who approved a price below the floor (or below cost), when, and "
            + "why")
    public record Approval(UUID approvedBy, String approvedByName, Instant approvedAt, String reason) {
    }

    @Schema(name = "MarginTier", description = "One price break as sent, per unit. applied = the break the line is "
            + "sold at")
    public record Tier(int minCartons, BigDecimal unitPrice, BigDecimal unitCost, BigDecimal floorUnitPrice,
                       BigDecimal suggestedUnitPrice, BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent,
                       String layer, String zone, boolean applied, BigDecimal marginAmount,
                       BigDecimal marginOnCostPercent, Approval approval) {
    }

    @Schema(name = "MarginLine", description = "One banded line at the price it is sold at: the applied break's price "
            + "on a quote sent, the accepted price on a quote converted. quotes: every break offered; orders and "
            + "reversals: the break sold. reversal = the line in force before a supplement, taken back by it (its "
            + "revenue, cost and margin negative; cartons and units stay positive)")
    public record Line(UUID quoteId, String quoteNumber, int lineNo, String sku, String role, UUID printProductTypeId,
                       String productTypeName, int cartons, int unitsPerCarton, long units, BigDecimal unitPrice,
                       BigDecimal unitCost, String zone, boolean reversal, BigDecimal revenue, BigDecimal cost,
                       BigDecimal marginAmount, BigDecimal marginOnCostPercent, List<Tier> tiers) {
    }

    @Schema(name = "MarginReview", description = "A price review of the revision reported, any outcome")
    public record Review(UUID reviewId, String outcome, UUID submittedBy, String submittedByName, Instant submittedAt,
                         UUID decidedBy, String decidedByName, Instant decidedAt, boolean belowCost, String reason) {
    }

    @Schema(name = "MarginRow", description = "An event of the period, dated by itself (rowAt) so a closed period never "
            + "moves. kind STANDARD: a standard quote sent (quotes) or converted (orders), its lines. SUPPLEMENT: a "
            + "supplement sent / applied, its CHANGE and ADD lines plus a reversal of each line it changes or removes, "
            + "so a SKU is counted once. PLATE (orders only): a plate set the company bears, made in the period - "
            + "rowAt = the making, plateSetId and plateCostBorneByCompany set, no lines, quote* = the order's standard "
            + "quote. A quote reopened or withdrawn after sending is a draft again with its bands cleared: it is not "
            + "listed until it is sent again")
    public record Row(UUID rowId, String kind, Instant rowAt, UUID quoteId, String quoteNumber, Integer revision,
                      String quoteStatus, UUID customerId, String customerName, UUID salesUserId, String salesName,
                      Instant sentAt, UUID orderId, String orderNumber, String orderStatus, Instant convertedAt,
                      boolean belowCost, Figures totals, List<Line> lines, List<Review> reviews, UUID plateSetId,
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
