package com.stockflow.order.internal.controller.dto;

import com.stockflow.order.internal.service.PlateWork;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A quote as the back office and the portal show it.
 *
 * @param status        as of now: a sent quote past its validity reads EXPIRED
 * @param legacy        drafted before 4B-2 on blanks and designs: kept to read, not sent, accepted or converted (QD-16)
 * @param fees          4B-3: the plate fee of each SKU produced for the first time, the shipping fee
 * @param proposed      4B-3: goods, fees, VAT and the total with tax at the proposed cartons (14 BR-09); a part not
 *                      known yet is null, and so is the total
 * @param accepted      the same as accepted; null until accepted
 * @param proposedTotal {@code proposed.total}, the total with tax
 * @param version       to send back with the next change
 * @param acceptedTotal VND, once accepted
 * @param customerName  whose quote it is, so the page needs no customer lookup; null for an unknown customer
 * @param customerCode  that customer's code
 * @param sentByName    who sent the quote, by name; null on the customer's copy, which names no account of the shop (as
 *                      {@link Transition#changedByName}), and before it is sent
 * @param respondedByName who answered it (accepted or asked for changes), by name; null on the customer's copy, and
 *                      before an answer
 * @param plannedDeliveryBatches QF: in how many deliveries the goods are expected to go; for the customer, as the offer
 *                      was last sent (null for one sent before the plan existed); null when unset
 * @param deliveryProvinceCode QF: the province the goods are expected to go to, with its name; null when unset
 * @param deliveryAddressId VC-7: the customer's address book entry the delivery address was taken from; null on the
 *                      customer's copy
 * @param pricingRequest quote rework 18/12 (HOP-DONG-API 6.7): the pricing request the quote was drawn from, with its
 *                      newer revision while the quote waits to be rebased on it; null on a quote of before and on the
 *                      customer's copy. There is no origin warehouse, freight estimate or shipping surcharge any more:
 *                      the unit cost carries the freight ("đơn giá đã gồm vận chuyển")
 * @param batchAmounts  "Giá trị dự kiến theo đợt": indicative, the payment plan is the contract's; the customer's too;
 *                      empty while a line is unpriced and on a quote of before
 * @param batchesFixed  true for a quote drawn from a request: lines, cartons and batches are read-only
 * @param projectId     flow audit 2026-12-03 §2: the design project of the quote; null on a legacy quote
 * @param projectName   its name
 * @param noProject     a legacy quote, drawn up before quotes had a project (Sales may bind one to its draft)
 * @param revising      flow audit §5.3: the customer was sent this quote and Sales are revising it; the customer reads
 *                      the offer last sent
 * @param revisionCause CUSTOMER_CHANGES or SALES_WITHDRAWN while revising, else null
 * @param revisionNote  Sales' reason when they took the quote back (SALES_WITHDRAWN), which the customer reads
 * @param pendingMergeAsks the customers' merge asks waiting on the quote (flow audit 2026-12-03 §4.4), Sales' view only
 */
public record QuoteResponse(UUID id, String quoteNumber, UUID customerId, String status, int revision,
                            Instant validUntil, String terms,
                            java.time.LocalDate requestedDeliveryDate, boolean legacy, List<Line> lines, List<Fee> fees,
                            boolean priced, Totals proposed, Totals accepted, BigDecimal proposedTotal,
                            BigDecimal acceptedTotal,
                            Instant sentAt,
                            UUID sentBy,
                            Instant respondedAt, UUID respondedBy, String customerFeedback, String cancellationReason,
                            Order convertedOrder, Instant convertedAt, List<Transition> history, Instant createdAt,
                            String createdBy, long version, String customerName, String customerCode,
                            String sentByName, String respondedByName, boolean priceReviewPending,
                            PriceReview priceReview, PriceCheck priceCheck, Integer plannedDeliveryBatches,
                            String deliveryProvinceCode, String deliveryProvinceName, UUID deliveryAddressId,
                            DeliveryAddress deliveryAddress, UUID projectId, String projectName,
                            boolean noProject, boolean revising, String revisionCause, String revisionNote,
                            List<com.stockflow.order.internal.service.Quotes.PendingMergeAsk> pendingMergeAsks,
                            com.stockflow.order.internal.service.Quotes.SupplementView supplement,
                            @io.swagger.v3.oas.annotations.media.Schema(example = "1", description = "Owner decision "
                                    + "2026-12-04 (Q7): how many customer merge asks wait where they stop this quote "
                                    + "being sent or its prices approved (409 QUOTE_MERGE_ASK_PENDING) - pendingMergeAsks "
                                    + "on the quote, plus, on a supplement, those on its base quote. Above 0 the Sales "
                                    + "Manager's Approve is refused until Sales absorb or decline the ask; 0 on the "
                                    + "customer's copy")
                            int pendingMergeAskCount,
                            @io.swagger.v3.oas.annotations.media.Schema(description = "Audit Q2: on a supplementary "
                                    + "quote, the customer's merge asks waiting on its base quote (where they asked), "
                                    + "which stop the supplement being sent or approved. Absorb one with POST "
                                    + "/quotes/{baseQuoteId}/merge-asks/{requestId}/absorption {version: "
                                    + "baseQuoteVersion} (its lines go into this supplement), decline it with POST "
                                    + "/quotes/{baseQuoteId}/merge-asks/{requestId}/decline. Empty on a standard quote "
                                    + "and on the customer's copy")
                            List<com.stockflow.order.internal.service.Quotes.BaseQuotePendingMergeAsk>
                                    baseQuotePendingMergeAsks,
                            @io.swagger.v3.oas.annotations.media.Schema(description = "B3.1: the quote or order this "
                                    + "draft was drawn up again from (\"Báo giá lại\"), exactly one of the two; null "
                                    + "on a quote drawn up afresh and on the customer's copy")
                            com.stockflow.order.internal.service.Quotes.RequotedFromView requotedFrom,
                            com.stockflow.order.internal.service.Quotes.PricingRequestRef pricingRequest,
                            List<com.stockflow.order.internal.service.Quotes.BatchAmount> batchAmounts,
                            boolean batchesFixed) {

    /**
     * VC-7, VC-8: where the goods go, as the quote kept it when Sales chose it - what the customer accepts and the order
     * is delivered to. On the customer's copy, of the offer as last sent.
     */
    public record DeliveryAddress(String recipientName, String phone, String line1, String line2, String wardCode,
                                  String wardName, String provinceCode, String provinceName, String countryCode,
                                  String postalCode, BigDecimal latitude, BigDecimal longitude, String geoSource) {
    }

    /**
     * A line: cartons of the customer's own SKU, priced per piece (kltn-docs 14 BR-08). Ordered by the carton, shown
     * with its pieces: {@code units} = {@code cartons} x {@code unitsPerCarton}.
     *
     * @param measure          {@code CARTON}; {@code UNIT} on a legacy line, which names a blank ({@code sku}), its
     *                         design and print specification, and counts units
     * @param moq              where the lowest tier starts, in the line's measure
     * @param proposedUnitPrice VND per piece at the proposed cartons
     * @param purchasability   whether the SKU may go on a new quote or order now ({@code PURCHASABLE},
     *                         {@code PRODUCT_NOT_PUBLISHED}, {@code PRODUCT_DISCONTINUED}, {@code VARIANT_NOT_PUBLISHED},
     *                         {@code SKU_NOT_ACTIVE}; kltn-docs 01 §5, chốt lại 2026-12-04): an accepted quote may be cancelled only when a line is not
     *                         {@code PURCHASABLE}; null on a legacy line
     * @param designName       R5-3: the name of the design the customer's SKU was made to; null when it has none
     * @param previewUrl       R5-3: a short-lived link showing the design's preview; null when there is none
     * @param productName      the name of the product the SKU belongs to, so a line reads as more than a code; null
     *                         for a SKU the product module does not know
     * @param variantName      the SKU's own (variant) name; null for an unknown SKU
     * @param batchCartons     VC-10: the cartons per planned delivery batch (the customer's copy too, 6.7)
     * @param cartonPrice      F3: the price of one carton at the proposed cartons - proposedUnitPrice x unitsPerCarton;
     *                         null when unpriced and on a legacy line
     * @param acceptedCartonPrice F3: acceptedUnitPrice x unitsPerCarton; null until accepted
     * @param print            task 3.1: what the SKU's design is printed with; descriptive, never priced; null for a
     *                         SKU with no design
     */
    public record Line(UUID id, int lineNo, String measure, String sku, Integer cartons, Integer unitsPerCarton,
                       int units, UUID designSnapshotId, String printSpec, boolean priced, Integer moq,
                       List<Tier> tiers, BigDecimal proposedUnitPrice, BigDecimal proposedLineTotal,
                       Integer acceptedCartons, Integer acceptedUnits, BigDecimal acceptedUnitPrice,
                       BigDecimal acceptedLineTotal, String taxClass, BigDecimal taxRate, BigDecimal proposedTax,
                       BigDecimal acceptedTax, String purchasability, String designName, String previewUrl,
                       String productName, String variantName, List<Integer> batchCartons,
                       BigDecimal cartonPrice, BigDecimal acceptedCartonPrice,
                       BigDecimal cartonSurchargePerCarton, String cartonSurchargeReason, LinePrintResponse print) {
    }

    /** A fee line with its VAT (14 BR-17, BR-20, BR-21); {@code amount} null for a plate fee not priced yet. */
    /**
     * @param reason                   CARTON_SURCHARGE: why, as the customer reads it (pricing plan section 4)
     * @param cartonSurchargePerCarton CARTON_SURCHARGE: per carton; amount = it x cartons
     * @param cartons                  CARTON_SURCHARGE: the line's cartons
     */
    public record Fee(UUID id, String kind, String sku, BigDecimal amount, String taxClass, BigDecimal taxRate,
                      BigDecimal tax, String reason, BigDecimal cartonSurchargePerCarton, Integer cartons) {
    }

    /** Goods, fees, VAT and the total with it. */
    public record Totals(BigDecimal subtotal, BigDecimal fees, BigDecimal tax, BigDecimal total) {
    }

    /**
     * B2.3: one price break against its band, as Sales read it - no cost, no margin, no percent.
     *
     * @param verdict {@code AT_OR_ABOVE_SUGGESTED}, {@code DISCRETION}, {@code BELOW_FLOOR}, {@code NO_COST},
     *                {@code COST_EXPIRED}, {@code BELOW_LOWEST_BREAK} or {@code NOT_PRICED}
     */
    public record PriceCheckTier(int minQuantity, BigDecimal unitPrice, BigDecimal floorUnitPrice,
                                 BigDecimal suggestedUnitPrice, java.time.LocalDate costValidUntil, String verdict,
                                 boolean needsApproval) {
    }

    public record PriceCheckLine(int lineNo, String sku, int cartons, boolean needsApproval,
                                 List<PriceCheckTier> tiers) {
    }

    /**
     * B2.3: the quote's prices against their bands; null on the customer's copy.
     *
     * @param ready    every break has a cost to measure it by (else sending answers QUOTE_PRICING_NOT_READY)
     * @param snapshot read from the bands it was sent with, not worked out now
     */
    public record PriceCheck(boolean needsApproval, boolean ready, boolean snapshot, List<PriceCheckLine> lines,
                             List<PlateFeeCheck> plateFees) {
    }

    /**
     * B2.5: one SKU's plate fee - required, refused or waiting, the floor below which it waits for approval, the
     * prefill, and the plates it is for: their method, how many the SKU prints with, and each making with its plates and
     * price ({@link PlateWork}).
     */
    public record PlateFeeCheck(String sku, String decision, String reason, BigDecimal floorAmount,
                                BigDecimal prefillAmount, BigDecimal amount, String verdict, boolean needsApproval,
                                String cause, String plateStatus, java.time.LocalDate keepUntil, String methodCode,
                                String methodName, Integer totalPlates, List<PlateWork.Making> makings) {
    }

    /**
     * B2.3: the latest submission of the prices to the Sales Manager; null when none and on the customer's copy.
     *
     * @param outcome {@code PENDING}, {@code APPROVED}, {@code REJECTED} or {@code WITHDRAWN}
     * @param note    a rejection's reason; an approval's note only when the approver showed it to Sales
     */
    public record PriceReview(UUID id, int revision, String outcome, Instant submittedAt, UUID submittedBy,
                              String submittedByName, Instant dueAt, Instant decidedAt, UUID decidedBy,
                              String decidedByName, String note, List<PriceCheckLine> lines) {
    }

    public record Tier(int minQuantity, BigDecimal unitPrice) {
    }

    public record Order(UUID orderId, String orderNumber, String status, BigDecimal total) {
    }

    /** @param changedByName R5-8: who made the step, by name; null on the customer's copy, as {@code changedBy} is */
    public record Transition(int revision, String fromStatus, String toStatus, String reason, Instant changedAt,
                             UUID changedBy, String changedByName) {
    }
}
