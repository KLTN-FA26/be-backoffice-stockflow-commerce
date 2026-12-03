package com.stockflow.order.internal.controller.dto;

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
 * @param originWarehouseId VC-9: staff only (null on the customer's copy), with its name
 * @param shippingFeeDerived VC-1: every carton line carries its surcharge, so the SHIPPING_FEE line is their sum; false
 *                      on the customer's copy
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
                            DeliveryAddress deliveryAddress, UUID originWarehouseId, String originWarehouseName,
                            boolean shippingFeeDerived, Freight freight) {

    /**
     * VC-7, VC-8: where the goods go, as the quote kept it when Sales chose it - what the customer accepts and the order
     * is delivered to. On the customer's copy, of the offer as last sent.
     */
    public record DeliveryAddress(String recipientName, String phone, String line1, String line2, String wardCode,
                                  String wardName, String provinceCode, String provinceName, String countryCode,
                                  String postalCode, BigDecimal latitude, BigDecimal longitude, String geoSource) {
    }

    /**
     * VC-2, VC-4 (HOP-DONG-API §3.3 Q2): the newest budget estimate of the quote beside its fee; staff only, null on the
     * customer's copy.
     *
     * @param matchesOffer whether it was estimated for exactly the offer as it stands - a send needs one that is
     * @param fee          the SHIPPING_FEE of the offer now (0 for none); {@code difference = fee - budget}
     */
    public record Freight(UUID estimateId, boolean matchesOffer, String status, String notPricedReason,
                          String routeKind, BigDecimal contingencyPercent, BigDecimal estimatedCost, BigDecimal budget,
                          BigDecimal suggestedFee, BigDecimal fee, BigDecimal difference, BigDecimal differencePercent,
                          Instant computedAt, String computedByName) {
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
     *                         {@code PRODUCT_INACTIVE}, {@code PRODUCT_DISCONTINUED}, {@code PRODUCT_NOT_APPROVED},
     *                         {@code VARIANT_NOT_ACTIVE}): an accepted quote may be cancelled only when a line is not
     *                         {@code PURCHASABLE}; null on a legacy line
     * @param designName       R5-3: the name of the design the customer's SKU was made to; null when it has none
     * @param previewUrl       R5-3: a short-lived link showing the design's preview; null when there is none
     * @param productName      the name of the product the SKU belongs to, so a line reads as more than a code; null
     *                         for a SKU the product module does not know
     * @param variantName      the SKU's own (variant) name; null for an unknown SKU
     * @param batchCartons     VC-10: the cartons per planned delivery batch; null on the customer's copy
     * @param shippingSurchargePerCarton VC-2: the surcharge per carton Sales set; null on the customer's copy, who
     *                         sees one shipping fee line
     * @param freightBudgetPerCarton VC-11: the budget of one carton as the revision was sent; staff only
     * @param cartonPrice      F3: the price of one carton at the proposed cartons - proposedUnitPrice x unitsPerCarton;
     *                         null when unpriced and on a legacy line
     * @param acceptedCartonPrice F3: acceptedUnitPrice x unitsPerCarton; null until accepted
     */
    public record Line(UUID id, int lineNo, String measure, String sku, Integer cartons, Integer unitsPerCarton,
                       int units, UUID designSnapshotId, String printSpec, boolean priced, Integer moq,
                       List<Tier> tiers, BigDecimal proposedUnitPrice, BigDecimal proposedLineTotal,
                       Integer acceptedCartons, Integer acceptedUnits, BigDecimal acceptedUnitPrice,
                       BigDecimal acceptedLineTotal, String taxClass, BigDecimal taxRate, BigDecimal proposedTax,
                       BigDecimal acceptedTax, String purchasability, String designName, String previewUrl,
                       String productName, String variantName, List<Integer> batchCartons,
                       BigDecimal shippingSurchargePerCarton, BigDecimal freightBudgetPerCarton,
                       BigDecimal cartonPrice, BigDecimal acceptedCartonPrice) {
    }

    /** A fee line with its VAT (14 BR-17, BR-20, BR-21); {@code amount} null for a plate fee not priced yet. */
    public record Fee(UUID id, String kind, String sku, BigDecimal amount, String taxClass, BigDecimal taxRate,
                      BigDecimal tax) {
    }

    /** Goods, fees, VAT and the total with it. */
    public record Totals(BigDecimal subtotal, BigDecimal fees, BigDecimal tax, BigDecimal total) {
    }

    /** From {@code minQuantity} cartons (units on a legacy line) up, {@code unitPrice} VND per piece. */
    /**
     * 14 BR-10: one price break measured against its reference.
     *
     * @param source {@code CUSTOMER_PRICE} or {@code STANDARD_PRICE}; null with no reference
     */
    public record PriceCheckTier(int minQuantity, BigDecimal unitPrice, BigDecimal referencePrice, String source,
                                 BigDecimal discountPercent, boolean needsApproval) {
    }

    public record PriceCheckLine(int lineNo, String sku, int cartons, boolean needsApproval,
                                 List<PriceCheckTier> tiers) {
    }

    /** 14 BR-10: a draft's prices as they stand; null once sent and on the customer's copy. */
    public record PriceCheck(BigDecimal thresholdPercent, boolean needsApproval, List<PriceCheckLine> lines) {
    }

    /**
     * 14 BR-10: the latest submission of the prices to the Sales Manager; null when none and on the customer's copy.
     *
     * @param outcome {@code PENDING}, {@code APPROVED}, {@code REJECTED} or {@code WITHDRAWN}
     */
    public record PriceReview(UUID id, int revision, String outcome, BigDecimal thresholdPercent, Instant submittedAt,
                              UUID submittedBy, String submittedByName, Instant decidedAt, UUID decidedBy,
                              String decidedByName, String reason, List<PriceCheckLine> lines) {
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
