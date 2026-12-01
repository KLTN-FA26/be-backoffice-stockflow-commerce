package com.stockflow.reporting.internal.controller.dto;

import com.stockflow.common.api.PageResponse;
import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * The freight P&L (VC-15; HOP-DONG-API §3.5): per order, the shipping fee charged against the vehicles booked, over
 * the loads dispatched in a period. Every amount is whole VND excluding VAT; the totals are over every row of the
 * filter, summed before rounding, so they may differ from the sum of the rows by one VND a row.
 */
@Schema(name = "FreightPnlReport", description = "Shipping fee charged against the vehicles booked, per order")
public record FreightPnlResponse(
        @Schema(description = "First business day (Asia/Ho_Chi_Minh), inclusive") LocalDate from,
        @Schema(description = "Last business day, inclusive") LocalDate to,
        Totals totals,
        PageResponse<Row> rows) {

    @Schema(name = "FreightPnlTotals", description = "Over every row of the filter, not only this page")
    public record Totals(
            int orders,
            @Schema(description = "Dispatched loads carrying the orders, priced or not") int loads,
            @Schema(description = "Of those, loads with no booked price: no cost counted - booked before the price "
                    + "was recorded, or priceUnavailableLoads")
            int unpricedLoads,
            BigDecimal feeAllocated,
            BigDecimal cost,
            BigDecimal margin,
            @Schema(description = "margin x 100 / feeAllocated, two decimals; null when feeAllocated is zero")
            BigDecimal marginPercent,
            @Schema(description = "Of the unpriced loads, those booked after the change whose API carrier gave no "
                    + "price for a trip with no or an incomplete budget (bookedPriceSource UNAVAILABLE)")
            int priceUnavailableLoads) {
    }

    @Schema(name = "FreightPnlRow", description = "One order with cartons on a load dispatched in the period")
    public record Row(
            UUID orderId,
            String orderNumber,
            UUID customerId,
            String customerName,
            @Schema(description = "The order's SHIPPING_FEE excluding VAT, less what was waived; address-change and "
                    + "redelivery fees are not in it") BigDecimal fee,
            @Schema(description = "The part of fee earned by the cartons that left in the period, by budget per carton "
                    + "(weightBasis BUDGET) or by carton count (CARTONS); each carton once - a redelivery earns no "
                    + "second share - and never more than what is left of the fee") BigDecimal feeAllocated,
            @Schema(description = "Each load's booked price excluding VAT times the order's share of the load")
            BigDecimal cost,
            @Schema(description = "feeAllocated - cost") BigDecimal margin,
            @Schema(description = "margin x 100 / feeAllocated, two decimals; null when feeAllocated is zero")
            BigDecimal marginPercent,
            int loads,
            int cartons,
            int unpricedLoads,
            @Schema(allowableValues = {"BUDGET", "CARTONS"}) String weightBasis,
            @Schema(description = "MIXED when a load was shared by carton count because a carton had no size",
                    allowableValues = {"VOLUME", "MIXED"}) String shareBasis,
            @Schema(description = "Of unpricedLoads, those booked after the change with no price (UNAVAILABLE)")
            int priceUnavailableLoads) {
    }
}
