package com.stockflow.order.internal.controller.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * B2.3 (KE-HOACH 3.8), D1: a quote's latest price review with each break's cost and margins - what the Sales Manager
 * weighs the approval on. Served only to {@code sales-quote-price-approvals:APPROVE}: Sales never read cost or margin
 * (BR-Q10).
 *
 * @param figuresAt {@code NOW} (waiting: the costs of now, what approving freezes), {@code APPROVAL} (what it was
 *                  approved on) or {@code SUBMISSION} (rejected, withdrawn, or waiting while a break has no cost now)
 * @param ready     false while a waiting review has a break or plate fee with no cost now: approving is refused
 * @param belowCost whether a break of the figures shown is under its cost: approving needs a note
 */
public record QuotePriceReviewMarginsResponse(UUID quoteId, UUID reviewId, int revision, String outcome,
                                              String figuresAt, boolean ready, boolean belowCost, Instant dueAt,
                                              List<Line> lines, List<PlateFee> plateFees) {

    /**
     * B2.5: a plate fee - its amount against the plates' cost, its floor (KE-HOACH 3.11.5).
     *
     * @param zone           {@code AT_OR_ABOVE_SUGGESTED} or {@code BELOW_FLOOR}
     * @param makings        SOAT-CODE-13 N3: the makings the fee charges in the figures shown (of now while waiting)
     * @param makingsChanged while waiting with the figures of now: whether those makings changed since the
     *                       submission; else null
     */
    public record PlateFee(int lineNo, String sku, BigDecimal price, BigDecimal plateCost, String zone,
                           BigDecimal submittedPlateCost, String submittedZone, List<Making> makings,
                           Boolean makingsChanged) {
    }

    /**
     * One making a plate fee charges: the set, its cause, its cost, its plates and the price of one (null when the cost
     * is not a whole price times the plates).
     */
    public record Making(UUID plateSetId, String cause, BigDecimal cost, int plateCount, BigDecimal unitPrice) {
    }

    /**
     * One break, in the figures of {@code figuresAt}, beside those it was submitted with.
     *
     * @param layer         {@code DEFAULT}, {@code PRODUCT_TYPE}, {@code SKU} or {@code SKU_BREAK}
     * @param marginOnPrice {@code (price - cost) / price}, percent to two decimals
     * @param marginAmount  {@code price - cost}, VND per unit
     * @param zone          {@code AT_OR_ABOVE_SUGGESTED}, {@code DISCRETION}, {@code BELOW_FLOOR} or {@code BELOW_COST}
     */
    public record Line(int lineNo, String sku, int minCartons, BigDecimal price, BigDecimal unitCost,
                       BigDecimal floorPrice, BigDecimal suggestedPrice, BigDecimal minMarkupPercent,
                       BigDecimal targetMarkupPercent, String layer, BigDecimal marginOnPrice, BigDecimal marginAmount,
                       String zone, BigDecimal submittedUnitCost, BigDecimal submittedFloorPrice,
                       String submittedZone) {
    }
}
