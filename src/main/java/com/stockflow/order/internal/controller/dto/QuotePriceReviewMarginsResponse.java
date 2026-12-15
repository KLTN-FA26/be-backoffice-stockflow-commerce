package com.stockflow.order.internal.controller.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * B2.3 (KE-HOACH 3.8): a quote's latest price review with each break's cost and margins - what the Sales Manager weighs
 * the approval on. Served only to {@code sales-quote-price-approvals:APPROVE}: Sales never read cost or margin (BR-Q10).
 *
 * @param belowCost whether a break is under its cost: approving needs a note, and never makes a SKU band
 */
public record QuotePriceReviewMarginsResponse(UUID quoteId, UUID reviewId, int revision, String outcome,
                                              boolean belowCost, Instant dueAt, List<Line> lines,
                                              List<PlateFee> plateFees) {

    /**
     * B2.5: a plate fee as submitted - its amount against the plates' cost, its floor (KE-HOACH 3.11.5).
     *
     * @param zone {@code AT_OR_ABOVE_SUGGESTED} or {@code BELOW_FLOOR}
     */
    public record PlateFee(int lineNo, String sku, BigDecimal price, BigDecimal plateCost, String zone) {
    }

    /**
     * One break as submitted.
     *
     * @param floorNow      the floor under the costs and policy in force now; null when it has no cost now
     * @param layer         {@code DEFAULT}, {@code PRODUCT_TYPE}, {@code SKU} or {@code SKU_BREAK}
     * @param marginOnPrice {@code (price - cost) / price}, percent to two decimals
     * @param marginAmount  {@code price - cost}, VND per unit
     * @param zone          {@code AT_OR_ABOVE_SUGGESTED}, {@code DISCRETION}, {@code BELOW_FLOOR} or {@code BELOW_COST}
     */
    public record Line(int lineNo, String sku, int minCartons, BigDecimal price, BigDecimal unitCost,
                       BigDecimal floorPrice, BigDecimal floorNow, BigDecimal suggestedPrice,
                       BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent, String layer,
                       BigDecimal marginOnPrice, BigDecimal marginAmount, String zone) {
    }
}
