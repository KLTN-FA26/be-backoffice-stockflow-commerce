package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Pricing plan 2026-12-03 section 5: the shipping fee an order is charged against the vehicle budget its quote was sent
 * with, whole and per delivery batch. Staff only; amounts in VND excl. VAT.
 *
 * @param shippingFeeCharged the order's SHIPPING_FEE
 * @param vehicleCost        the vehicles as priced at the send; null when not priced
 * @param vehicleBudget      the cost plus the contingency then in force; null when the quote had no budget
 * @param distanceFee        the shipping fee by distance band x m3 the send suggested; null before the policy existed
 * @param margin             shippingFeeCharged - vehicleBudget; null without a budget
 * @param marginPercent      margin x 100 / vehicleBudget, two decimals
 */
@Schema(description = "Pricing plan 2026-12-03 section 5: freight charged against the vehicle budget (staff only)")
public record OrderFreightMarginResponse(UUID orderId, String orderNumber, UUID quoteId, Integer quoteRevision,
                                         String budgetStatus, String notPricedReason, BigDecimal contingencyPercent,
                                         BigDecimal shippingFeeCharged, BigDecimal vehicleCost,
                                         BigDecimal vehicleBudget, BigDecimal distanceFee, BigDecimal margin,
                                         BigDecimal marginPercent, List<Batch> batches) {

    /** One delivery batch: charged = each line's shipping surcharge per carton x its cartons in the batch. */
    public record Batch(int batchNo, BigDecimal charged, BigDecimal vehicleCost, BigDecimal vehicleBudget,
                        BigDecimal distanceFee, BigDecimal margin) {
    }
}
