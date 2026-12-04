package com.stockflow.reporting.internal.controller.dto;

import com.stockflow.common.api.PageResponse;
import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The freight P&L report (VC-15; owner decision 2026-12-04): per order, the shipping fee charged against the vehicle
 * budget its quote was sent with, for the orders whose contract was signed in the months asked. Amounts in VND excl.
 * VAT; staff figures.
 */
@Schema(name = "FreightPnlReport", description = "Freight charged against the vehicle budget, per order, over months")
public record FreightPnlReportResponse(
        @Schema(description = "The first month, YYYY-MM", example = "2026-11") String from,
        @Schema(description = "The last month, YYYY-MM, inclusive", example = "2026-12") String to,
        Totals totals,
        PageResponse<Row> rows) {

    @Schema(name = "FreightPnlTotals", description = "Over every order of the filter, not only this page")
    public record Totals(
            @Schema(description = "The SHIPPING_FEE of every order") BigDecimal shippingFeeCharged,
            @Schema(description = "The vehicles as priced at the send, over every order that has them")
            BigDecimal vehicleCost,
            @Schema(description = "Cost plus contingency over the priced orders only; null when none is priced",
                    nullable = true) BigDecimal vehicleBudget,
            @Schema(description = "Charged - budget over the priced orders only; null when none is priced",
                    nullable = true) BigDecimal margin,
            @Schema(description = "margin x 100 / vehicleBudget, two decimals; null when none is priced",
                    nullable = true) BigDecimal marginPercent,
            @Schema(description = "The orders of the filter, priced or not") long orders) {
    }

    /** The order's freight margin ({@code GET /api/v1/orders/{id}/freight-margin}) with its customer. */
    @Schema(name = "FreightPnlRow", description = "One order's freight margin")
    public record Row(UUID orderId, String orderNumber, UUID quoteId,
                      @Schema(nullable = true) Integer quoteRevision,
                      @Schema(nullable = true) String budgetStatus,
                      @Schema(nullable = true) String notPricedReason,
                      @Schema(nullable = true) BigDecimal contingencyPercent,
                      BigDecimal shippingFeeCharged,
                      @Schema(nullable = true) BigDecimal vehicleCost,
                      @Schema(nullable = true) BigDecimal vehicleBudget,
                      @Schema(nullable = true) BigDecimal distanceFee,
                      @Schema(nullable = true) BigDecimal margin,
                      @Schema(nullable = true) BigDecimal marginPercent,
                      List<Batch> batches,
                      UUID customerId,
                      @Schema(nullable = true) String customerCode,
                      @Schema(nullable = true) String customerName,
                      @Schema(description = "The day the order's first contract was signed: the period is read "
                              + "against it") LocalDate contractSignedOn) {
    }

    @Schema(name = "FreightPnlBatch", description = "One delivery batch")
    public record Batch(int batchNo, @Schema(nullable = true) BigDecimal charged,
                        @Schema(nullable = true) BigDecimal vehicleCost,
                        @Schema(nullable = true) BigDecimal vehicleBudget,
                        @Schema(nullable = true) BigDecimal distanceFee,
                        @Schema(nullable = true) BigDecimal margin) {
    }
}
