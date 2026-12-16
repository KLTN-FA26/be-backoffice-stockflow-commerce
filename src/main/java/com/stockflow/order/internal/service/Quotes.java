package com.stockflow.order.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.QuoteStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * B2B quotes (SCRUM-426/448, 03-state-machines §18, F-CART).
 *
 * <p>Sales drafts, sends, revises after the customer's feedback, cancels a draft and converts an accepted
 * quote into its one sales order. The customer — only the customer, on the portal — accepts or asks for
 * changes: the company issues an offer, the customer assents to it, and neither does the other's part.
 * A portal user reaches only their own customer's quotes, and only once sent; anything else answers 404.</p>
 *
 * <p>Every change names the {@code version} the caller last read and is refused (409
 * {@code OPTIMISTIC_LOCK}) if the quote moved since, so nobody accepts or revises a quote they did not
 * see. Prices are set by Sales as tiers and resolved by the server; the cartons too - the customer accepts the cartons
 * offered or asks for a revision (VC-16).</p>
 *
 * <p>4B-2 (kltn-docs 14 BR-04, BR-07, BR-08): a line is cartons of one of the customer's own SKUs; a tier starts at a
 * number of cartons and prices one piece. A quote drafted before on blanks and designs is kept to read
 * ({@code legacy}, QD-16): its lines count units, and it is not sent, accepted or converted.</p>
 */
public interface Quotes {

    /**
     * A price break.
     *
     * @param minQuantity where it starts: cartons (units on a legacy line)
     * @param unitPrice   VND for one piece
     */
    record Tier(int minQuantity, BigDecimal unitPrice) {
    }

    /**
     * A line as Sales writes it.
     *
     * @param sku     one of the customer's own SKUs
     * @param cartons cartons proposed - and accepted: the customer no longer picks another number (VC-16)
     * @param tiers   empty to start from the customer's own price for the SKU (13 BR-05)
     * @param unpricedWithoutOwnPrice with no tiers and no own price at these cartons, leave the line unpriced instead of
     *                refusing it: a draft the system prefills from a customer's quote request (kltn-docs 16 §4.2, 14
     *                BR-22) is Sales' to finish, and a missing price must not stop it from being drawn up
     * @param batchCartons VC-10: the cartons in each planned delivery batch; null for the even split
     * @param shippingSurchargePerCarton VC-2: whole VND 0..10 000 000; null while not set (the quote is not sent so)
     * @param amendsOrderLineId flow audit 2026-12-03 §6.3, on a supplementary quote only: the order line this line
     *                changes (its new cartons and price); null for a SKU it adds. An order line not named stays as it is
     * @param cartonSurchargePerCarton pricing plan 2026-12-03 section 4: a surcharge per carton, whole VND 1..10 000 000,
     *                with {@code cartonSurchargeReason} (1..200 characters, which the customer reads); both null for none
     */
    record Line(String sku, int cartons, List<Tier> tiers, boolean unpricedWithoutOwnPrice, List<Integer> batchCartons,
                BigDecimal shippingSurchargePerCarton, BigDecimal cartonPrice, UUID amendsOrderLineId,
                BigDecimal cartonSurchargePerCarton, String cartonSurchargeReason) {

        /** Without a surcharge per carton (pricing plan section 4). */
        public Line(String sku, int cartons, List<Tier> tiers, boolean unpricedWithoutOwnPrice,
                    List<Integer> batchCartons, BigDecimal shippingSurchargePerCarton, BigDecimal cartonPrice,
                    UUID amendsOrderLineId) {
            this(sku, cartons, tiers, unpricedWithoutOwnPrice, batchCartons, shippingSurchargePerCarton, cartonPrice,
                    amendsOrderLineId, null, null);
        }

        /** A line naming no order line: every line of a standard quote. */
        public Line(String sku, int cartons, List<Tier> tiers, boolean unpricedWithoutOwnPrice,
                    List<Integer> batchCartons, BigDecimal shippingSurchargePerCarton, BigDecimal cartonPrice) {
            this(sku, cartons, tiers, unpricedWithoutOwnPrice, batchCartons, shippingSurchargePerCarton, cartonPrice,
                    null);
        }

        /**
         * A line priced by tiers or the customer's own price - no carton price (before F3).
         *
         * <p>{@code cartonPrice} (F3, owner decision 2026-12-03): the price of one carton, whole VND, instead of tiers -
         * stored as one tier from the line's cartons at the price of one piece, which it must divide into.</p>
         */
        public Line(String sku, int cartons, List<Tier> tiers, boolean unpricedWithoutOwnPrice,
                    List<Integer> batchCartons, BigDecimal shippingSurchargePerCarton) {
            this(sku, cartons, tiers, unpricedWithoutOwnPrice, batchCartons, shippingSurchargePerCarton, null);
        }

        /** A line without its shipping yet (an even split, no surcharge). */
        public Line(String sku, int cartons, List<Tier> tiers, boolean unpricedWithoutOwnPrice) {
            this(sku, cartons, tiers, unpricedWithoutOwnPrice, null, null);
        }

        /**
         * A line Sales writes: without tiers it starts from the customer's own price, and is refused when there is none.
         */
        public Line(String sku, int cartons, List<Tier> tiers) {
            this(sku, cartons, tiers, false);
        }
    }

    /**
     * @param requestedDeliveryDate the date the customer asks to receive the goods (SCRUM-502); Sales sets it while
     *                              the quote is a draft, it must not be in the past, and null means none was asked
     * @param plannedDeliveryBatches in how many deliveries the goods are expected to go, 1..20 (QF); null: 1
     * @param deliveryProvinceCode  the province the goods are expected to go to (QF), with its name: both or neither;
     *                              with a delivery address, the address's (a different one is refused)
     * @param deliveryAddressId     VC-7: one of the customer's SHIPPING addresses, snapshotted on the quote; null for none
     *                              yet (a draft may be priced by province alone)
     * @param originWarehouseId     VC-9: the ACTIVE warehouse the goods are expected to leave from; null for none yet
     * @param removedOrderLineIds   flow audit 2026-12-03 §6.3, on a supplementary quote only: the order lines it removes
     */
    record Draft(Instant validUntil, String terms, List<Line> lines, java.time.LocalDate requestedDeliveryDate,
                 List<Fee> fees, Integer plannedDeliveryBatches, String deliveryProvinceCode,
                 String deliveryProvinceName, UUID deliveryAddressId, UUID originWarehouseId,
                 List<UUID> removedOrderLineIds) {

        /** A draft removing no order line: every draft of a standard quote. */
        public Draft(Instant validUntil, String terms, List<Line> lines, java.time.LocalDate requestedDeliveryDate,
                     List<Fee> fees, Integer plannedDeliveryBatches, String deliveryProvinceCode,
                     String deliveryProvinceName, UUID deliveryAddressId, UUID originWarehouseId) {
            this(validUntil, terms, lines, requestedDeliveryDate, fees, plannedDeliveryBatches, deliveryProvinceCode,
                    deliveryProvinceName, deliveryAddressId, originWarehouseId, List.of());
        }

        /** A draft without a delivery address or an origin warehouse (VC-7, VC-9). */
        public Draft(Instant validUntil, String terms, List<Line> lines, java.time.LocalDate requestedDeliveryDate,
                     List<Fee> fees, Integer plannedDeliveryBatches, String deliveryProvinceCode,
                     String deliveryProvinceName) {
            this(validUntil, terms, lines, requestedDeliveryDate, fees, plannedDeliveryBatches, deliveryProvinceCode,
                    deliveryProvinceName, null, null);
        }

        /** A draft without a delivery plan (QF). */
        public Draft(Instant validUntil, String terms, List<Line> lines, java.time.LocalDate requestedDeliveryDate,
                     List<Fee> fees) {
            this(validUntil, terms, lines, requestedDeliveryDate, fees, null, null, null);
        }

        /** A draft without fee lines Sales entered (a plate fee the system adds still comes, unpriced). */
        public Draft(Instant validUntil, String terms, List<Line> lines, java.time.LocalDate requestedDeliveryDate) {
            this(validUntil, terms, lines, requestedDeliveryDate, List.of());
        }

        /** A draft without a requested delivery date. */
        public Draft(Instant validUntil, String terms, List<Line> lines) {
            this(validUntil, terms, lines, null, List.of());
        }

        public Draft {
            fees = fees == null ? List.of() : List.copyOf(fees);
            removedOrderLineIds = removedOrderLineIds == null ? List.of() : List.copyOf(removedOrderLineIds);
        }
    }

    /**
     * A fee line as Sales writes it (4B-3; kltn-docs 14 BR-17, BR-20).
     *
     * @param kind   {@code PLATE_FEE} or {@code SHIPPING_FEE}
     * @param sku    the SKU a plate fee is for - one on the quote whose plates the fee rule requires a fee for (B2.5,
     *               {@code PlateFeeRule}); null for shipping
     * @param amount whole VND; for a plate fee, null - or the amount it was prefilled with, sent back - takes the
     *               plates' cost and follows it while left so (SOAT-CODE-8 #2); a typed amount is kept, and below the
     *               cost waits for the Sales Manager
     * @param taxRate a plate fee only: its own VAT percent, which Sales may set; null takes the STANDARD rate of the
     *               day (the default plate fees went with B2.5)
     */
    record Fee(com.stockflow.order.api.FeeKind kind, String sku, BigDecimal amount, BigDecimal taxRate) {

        public Fee(com.stockflow.order.api.FeeKind kind, String sku, BigDecimal amount) {
            this(kind, sku, amount, null);
        }
    }

    /**
     * A fee line as read, with its VAT.
     *
     * @param amount  null for a plate fee not priced yet
     * @param taxRate null while the SKU's product has no tax class
     * @param tax     the amount at the rate, rounded to the dong; null until both are known
     */
    record FeeView(UUID id, com.stockflow.order.api.FeeKind kind, String sku, BigDecimal amount, String taxClass,
                   BigDecimal taxRate, BigDecimal tax, String reason, BigDecimal cartonSurchargePerCarton,
                   Integer cartons) {

        /**
         * Not a carton surcharge.
         *
         * <p>{@code reason}, {@code cartonSurchargePerCarton}, {@code cartons} (pricing plan section 4): on a
         * CARTON_SURCHARGE line, why, how much a carton and over how many cartons - what the customer reads.</p>
         */
        public FeeView(UUID id, com.stockflow.order.api.FeeKind kind, String sku, BigDecimal amount, String taxClass,
                       BigDecimal taxRate, BigDecimal tax) {
            this(id, kind, sku, amount, taxClass, taxRate, tax, null, null, null);
        }
    }

    /**
     * The three totals of an offer (kltn-docs 14 BR-09): the goods, the fee lines, the VAT, and the total with it. A
     * part not known yet - a line or fee unpriced, a rate missing - is null, and so is the total.
     */
    record Totals(BigDecimal subtotal, BigDecimal fees, BigDecimal tax, BigDecimal total) {
    }

    /**
     * @param projectId the customer's design project the quote is drawn up for (flow audit 2026-12-03 §2): required,
     *                  QUOTE_PROJECT_REQUIRED; every line's SKU must be of a design in it
     */
    record Create(UUID requestId, UUID customerId, UUID projectId, Draft draft) {
    }

    /**
     * @param measure           {@code CARTON}; {@code UNIT} on a line drafted before 4B-2 (a blank, a design, units)
     * @param cartons           cartons proposed; null on a legacy line
     * @param unitsPerCarton    pieces per carton fixed on the line; null on a legacy line
     * @param units             pieces proposed (cartons x pieces per carton; the units of a legacy line)
     * @param designSnapshotId  the design printed on the blank of a legacy line; null on a carton line
     * @param printSpec         how the blank of a legacy line is printed; null on a carton line
     * @param priced            false for a line drafted without a price - only a reorder drafted before team plan 5-2
     *                          has one (R1): no tiers, and {@code moq}, {@code proposedUnitPrice},
     *                          {@code proposedLineTotal} are null
     * @param moq               where the lowest tier starts, in the line's measure
     * @param proposedUnitPrice the price of one piece at the proposed cartons, computed on the server
     * @param proposedLineTotal {@code units} x {@code proposedUnitPrice}
     * @param acceptedCartons   cartons accepted; null until accepted, and on a legacy line
     * @param acceptedUnits     pieces accepted; null until accepted
     * @param taxClass          the product's tax class copied with the price (4B-3, 14 BR-21); null while it has none
     * @param taxRate           its VAT rate, a percentage
     * @param proposedTax       the VAT of {@code proposedLineTotal}; null without a rate or a price
     * @param acceptedTax       the VAT of {@code acceptedLineTotal}
     * @param purchasability    whether the SKU may go on a new quote or order now (kltn-docs 01 BR-04), read when the
     *                          quote is shown: an accepted quote is cancelled only when a line is not
     *                          {@code PURCHASABLE} (decision 2026-10-17); null on a legacy line, and for a SKU the
     *                          product module did not answer for
     * @param designName        R5-3: the name of the design the customer's SKU was made to; null for a SKU with none
     * @param previewUrl        R5-3: a short-lived link showing that design's preview; null when there is none
     * @param productName       the name of the product the SKU belongs to, so a reader tells lines apart without
     *                          knowing SKU codes; null for a SKU the product module does not know
     * @param variantName       the name of the SKU itself (its variant); null for an unknown SKU
     * @param batchCartons      VC-10: the cartons per planned delivery batch; staff only (null on the customer's copy)
     * @param shippingSurchargePerCarton VC-2: the surcharge per carton Sales set; staff only - the customer sees one
     *                          SHIPPING_FEE line
     * @param print             what the SKU's approved design is printed with (task 3.1), for staff and customer
     *                          alike; descriptive only, no price reads it. Null for a SKU with no design
     */
    record LineView(UUID id, int lineNo, String measure, String sku, Integer cartons, Integer unitsPerCarton,
                    int units, UUID designSnapshotId, String printSpec, boolean priced, Integer moq, List<Tier> tiers,
                    BigDecimal proposedUnitPrice, BigDecimal proposedLineTotal, Integer acceptedCartons,
                    Integer acceptedUnits, BigDecimal acceptedUnitPrice, BigDecimal acceptedLineTotal,
                    String taxClass, BigDecimal taxRate, BigDecimal proposedTax, BigDecimal acceptedTax,
                    com.stockflow.product.api.Purchasability purchasability, String designName, String previewUrl,
                    String productName, String variantName, List<Integer> batchCartons,
                    BigDecimal shippingSurchargePerCarton, BigDecimal cartonSurchargePerCarton,
                    String cartonSurchargeReason, com.stockflow.design.api.DesignPrint print) {

        /** Without the print facts of the line's design (task 3.1: descriptive, never priced). */
        public LineView(UUID id, int lineNo, String measure, String sku, Integer cartons, Integer unitsPerCarton,
                        int units, UUID designSnapshotId, String printSpec, boolean priced, Integer moq,
                        List<Tier> tiers, BigDecimal proposedUnitPrice, BigDecimal proposedLineTotal,
                        Integer acceptedCartons, Integer acceptedUnits, BigDecimal acceptedUnitPrice,
                        BigDecimal acceptedLineTotal, String taxClass, BigDecimal taxRate, BigDecimal proposedTax,
                        BigDecimal acceptedTax, com.stockflow.product.api.Purchasability purchasability,
                        String designName, String previewUrl, String productName, String variantName,
                        List<Integer> batchCartons, BigDecimal shippingSurchargePerCarton,
                        BigDecimal cartonSurchargePerCarton, String cartonSurchargeReason) {
            this(id, lineNo, measure, sku, cartons, unitsPerCarton, units, designSnapshotId, printSpec, priced, moq,
                    tiers, proposedUnitPrice, proposedLineTotal, acceptedCartons, acceptedUnits, acceptedUnitPrice,
                    acceptedLineTotal, taxClass, taxRate, proposedTax, acceptedTax, purchasability, designName,
                    previewUrl, productName, variantName, batchCartons, shippingSurchargePerCarton,
                    cartonSurchargePerCarton, cartonSurchargeReason, null);
        }

        /** Without a surcharge per carton (pricing plan 2026-12-03 section 4; the customer reads both). */
        public LineView(UUID id, int lineNo, String measure, String sku, Integer cartons, Integer unitsPerCarton,
                        int units, UUID designSnapshotId, String printSpec, boolean priced, Integer moq,
                        List<Tier> tiers, BigDecimal proposedUnitPrice, BigDecimal proposedLineTotal,
                        Integer acceptedCartons, Integer acceptedUnits, BigDecimal acceptedUnitPrice,
                        BigDecimal acceptedLineTotal, String taxClass, BigDecimal taxRate, BigDecimal proposedTax,
                        BigDecimal acceptedTax, com.stockflow.product.api.Purchasability purchasability,
                        String designName, String previewUrl, String productName, String variantName,
                        List<Integer> batchCartons, BigDecimal shippingSurchargePerCarton) {
            this(id, lineNo, measure, sku, cartons, unitsPerCarton, units, designSnapshotId, printSpec, priced, moq,
                    tiers, proposedUnitPrice, proposedLineTotal, acceptedCartons, acceptedUnits, acceptedUnitPrice,
                    acceptedLineTotal, taxClass, taxRate, proposedTax, acceptedTax, purchasability, designName,
                    previewUrl, productName, variantName, batchCartons, shippingSurchargePerCarton, null, null);
        }

        /** Without the shipping of the line (VC-2, VC-10). */
        public LineView(UUID id, int lineNo, String measure, String sku, Integer cartons, Integer unitsPerCarton,
                        int units, UUID designSnapshotId, String printSpec, boolean priced, Integer moq,
                        List<Tier> tiers, BigDecimal proposedUnitPrice, BigDecimal proposedLineTotal,
                        Integer acceptedCartons, Integer acceptedUnits, BigDecimal acceptedUnitPrice,
                        BigDecimal acceptedLineTotal, String taxClass, BigDecimal taxRate, BigDecimal proposedTax,
                        BigDecimal acceptedTax, com.stockflow.product.api.Purchasability purchasability,
                        String designName, String previewUrl, String productName, String variantName) {
            this(id, lineNo, measure, sku, cartons, unitsPerCarton, units, designSnapshotId, printSpec, priced, moq,
                    tiers, proposedUnitPrice, proposedLineTotal, acceptedCartons, acceptedUnits, acceptedUnitPrice,
                    acceptedLineTotal, taxClass, taxRate, proposedTax, acceptedTax, purchasability, designName,
                    previewUrl, productName, variantName, null, null);
        }

        /** Without the product and variant names. */
        public LineView(UUID id, int lineNo, String measure, String sku, Integer cartons, Integer unitsPerCarton,
                        int units, UUID designSnapshotId, String printSpec, boolean priced, Integer moq,
                        List<Tier> tiers, BigDecimal proposedUnitPrice, BigDecimal proposedLineTotal,
                        Integer acceptedCartons, Integer acceptedUnits, BigDecimal acceptedUnitPrice,
                        BigDecimal acceptedLineTotal, String taxClass, BigDecimal taxRate, BigDecimal proposedTax,
                        BigDecimal acceptedTax, com.stockflow.product.api.Purchasability purchasability,
                        String designName, String previewUrl) {
            this(id, lineNo, measure, sku, cartons, unitsPerCarton, units, designSnapshotId, printSpec, priced, moq,
                    tiers, proposedUnitPrice, proposedLineTotal, acceptedCartons, acceptedUnits, acceptedUnitPrice,
                    acceptedLineTotal, taxClass, taxRate, proposedTax, acceptedTax, purchasability, designName,
                    previewUrl, null, null);
        }

        /** Without the design shown beside the SKU. */
        public LineView(UUID id, int lineNo, String measure, String sku, Integer cartons, Integer unitsPerCarton,
                        int units, UUID designSnapshotId, String printSpec, boolean priced, Integer moq,
                        List<Tier> tiers, BigDecimal proposedUnitPrice, BigDecimal proposedLineTotal,
                        Integer acceptedCartons, Integer acceptedUnits, BigDecimal acceptedUnitPrice,
                        BigDecimal acceptedLineTotal, String taxClass, BigDecimal taxRate, BigDecimal proposedTax,
                        BigDecimal acceptedTax, com.stockflow.product.api.Purchasability purchasability) {
            this(id, lineNo, measure, sku, cartons, unitsPerCarton, units, designSnapshotId, printSpec, priced, moq,
                    tiers, proposedUnitPrice, proposedLineTotal, acceptedCartons, acceptedUnits, acceptedUnitPrice,
                    acceptedLineTotal, taxClass, taxRate, proposedTax, acceptedTax, purchasability, null, null,
                    null, null);
        }
    }

    /** @param changedByName R5-8: the display name of {@code changedBy}; null on the customer's copy, as is the id */
    record Transition(int revision, QuoteStatus fromStatus, QuoteStatus toStatus, String reason, Instant changedAt,
                      UUID changedBy, String changedByName) {

        public Transition(int revision, QuoteStatus fromStatus, QuoteStatus toStatus, String reason, Instant changedAt,
                          UUID changedBy) {
            this(revision, fromStatus, toStatus, reason, changedAt, changedBy, null);
        }
    }

    record ConvertedOrder(UUID orderId, String orderNumber, OrderStatus status, BigDecimal total) {
    }

    /**
     * Flow audit 2026-12-03 §6: what a supplementary quote does to its order, or - on a standard quote whose order was
     * amended - the supplements applied to it.
     *
     * @param kind             STANDARD or SUPPLEMENT
     * @param baseQuoteId      the converted quote a supplement continues; null on a standard quote
     * @param amendsOrderId    the order it amends; null on a standard quote
     * @param supplementNo     n of {@code -BSn}; null on a standard quote
     * @param lines            per quote line, what it does to the order (KEEP, CHANGE, ADD) and what it was
     * @param removals         the order lines it removes, with whether their plate fee goes with them
     * @param orderTotalBefore the order's total with tax as it stands (before the supplement is applied)
     * @param shippingFeeBefore the order's shipping fee as it stands; null when it has none
     * @param amendments       on a standard quote: the supplements applied to its order, oldest first
     * @param amendsOrderNumber the number of the order it amends; null on a standard quote, and on the customer's copy
     *                         while that order is still a DRAFT (17 §5.2: the customer meets it once its contract is
     *                         sent, as the base quote's {@code convertedOrderNumber})
     * @param baseQuoteNumber  the number of the quote it continues ({@code QT-...}, which {@code -BSn} extends); null on a
     *                         standard quote
     */
    record SupplementView(String kind, UUID baseQuoteId, UUID amendsOrderId, Integer supplementNo,
                          List<SupplementLine> lines, List<SupplementRemoval> removals, BigDecimal orderTotalBefore,
                          BigDecimal shippingFeeBefore, List<AmendmentView> amendments, String amendsOrderNumber,
                          String baseQuoteNumber) {
    }

    /** One quote line of a supplement: its role and the order line it continues, as it was. */
    record SupplementLine(UUID lineId, String sku, String role, UUID orderLineId, Integer cartonsBefore,
                          BigDecimal unitPriceBefore) {
    }

    /** An order line a supplement removes, as it was; {@code plateFeeRemoved} when its plate fee goes with it. */
    record SupplementRemoval(UUID orderLineId, String sku, int cartonsBefore, BigDecimal unitPriceBefore,
                             boolean plateFeeRemoved) {
    }

    /** A supplement applied to the order. */
    record AmendmentView(UUID supplementQuoteId, String quoteNumber, Integer contractRevision, BigDecimal totalBefore,
                         BigDecimal totalAfter, Instant appliedAt) {
    }

    /**
     * @param status the status as of now: a sent quote past its validity reads EXPIRED even before the
     *               expiry sweep has written it
     * @param legacy        drafted before 4B-2 on blanks and designs: kept to read (QD-16)
     * @param proposedTotal the total with tax at the proposed cartons ({@code proposed.total()}); null while a part of
     *                      it is not known
     * @param acceptedTotal the total with tax accepted; null until accepted
     * @param customerName  the customer's name, so a page names whose quote it is without a customer lookup
     * @param customerCode  the customer's code
     * @param sentByName    the display name of {@code sentBy}, for the back office; null on the customer's copy, which
     *                      names no account (as {@link Transition#changedByName})
     * @param respondedByName the display name of {@code respondedBy}, for the back office; null on the customer's copy
     * @param priceReviewPending 14 BR-10: the draft waits for the Sales Manager to approve its prices; always false on
     *                      the customer's copy, which never sees a draft
     * @param priceReview   14 BR-10: the latest submission of the quote's prices to the Sales Manager, whatever became of
     *                      it; null when there was none, and on the customer's copy
     * @param priceCheck    14 BR-10: how a draft's prices stand against their references right now - what sending it
     *                      would decide; null once sent, and on the customer's copy
     * @param plannedDeliveryBatches the delivery plan of the offer shown (QF): for the customer, of the offer as last
     *                      sent - null for an offer sent before the plan existed
     * @param deliveryAddressId VC-7: the book entry the address was taken from; null on the customer's copy
     * @param deliveryAddress VC-7, VC-8: where the goods go, as the offer shown has it - for the customer, the offer as
     *                      last sent; null when the offer has none
     * @param originWarehouseId VC-9: staff only; null on the customer's copy
     * @param originWarehouseName its name; staff only
     * @param shippingFeeDerived VC-1: every carton line carries its surcharge, so the fee line is theirs; false on the
     *                      customer's copy
     * @param freight       VC-2, VC-4: the newest budget estimate beside the fee; staff only, null on the customer's copy
     * @param projectId     flow audit 2026-12-03 §2: the design project; null on a quote drawn up before projects
     * @param projectName   its name
     * @param noProject     no project: a legacy quote, labelled so until Sales binds one to its draft (not {@code legacy},
     *                      which says the lines are blanks and designs, drafted before 4B-2)
     * @param revising      flow audit 2026-12-03 §5.3: the customer was sent this quote and it is a draft again, which
     *                      the customer reads as "Sales are revising it" with the offer last sent
     * @param revisionCause why: CUSTOMER_CHANGES or SALES_WITHDRAWN; null when not revising
     * @param revisionNote  the reason Sales gave when they took it back; null otherwise
     * @param pendingMergeAskCount owner decision 2026-12-04 (Q7): how many merge asks wait where they stop this quote
     *                      being sent or its prices approved ({@code QUOTE_MERGE_ASK_PENDING}) - on the quote, and on a
     *                      supplement's base quote too; 0 on the customer's copy
     */
    /**
     * A customer's merge ask waiting on the quote (flow audit 2026-12-03 §4.4), as Sales read it beside the lines: what
     * to absorb or decline. {@code onExisting} REPLACE / ADD for a design on the quote; {@code cartonsOnQuoteNow}, that
     * line's cartons now, null for a design not on it.
     */
    record PendingMergeAsk(UUID requestId, Instant requestedAt, UUID deliveryAddressId, String deliveryAddressLabel,
                           java.time.LocalDate desiredDeliveryDate, List<PendingMergeLine> lines,
                           List<java.time.LocalDate> desiredDeliveryDates) {
    }

    record PendingMergeLine(UUID designId, String designName, String customerSku, int cartons, String onExisting,
                            Integer cartonsOnQuoteNow) {
    }

    /**
     * Audit Q2: a customer's merge ask waiting on the base quote of a supplement - where the customer asked, since an
     * ask names the quote they chose, never the supplement - shown on the supplement so Sales act on it there. It is
     * absorbed with {@code POST /quotes/{baseQuoteId}/merge-asks/{requestId}/absorption} at {@code baseQuoteVersion}
     * (the lines go into this supplement) and declined with {@code .../decline}. {@code cartonsOnQuoteNow} reads the
     * supplement's lines.
     */
    record BaseQuotePendingMergeAsk(UUID requestId, UUID baseQuoteId, String baseQuoteNumber, long baseQuoteVersion,
                                    Instant requestedAt, UUID deliveryAddressId, String deliveryAddressLabel,
                                    java.time.LocalDate desiredDeliveryDate, List<PendingMergeLine> lines,
                                    List<java.time.LocalDate> desiredDeliveryDates) {
    }

    /**
     * B3.1: the quote or order a draft was drawn up again from ("Báo giá lại", {@code quote.requoted_from_*}) - exactly
     * one of the two; null on a quote drawn up afresh and on the customer's copy.
     */
    record RequotedFromView(UUID quoteId, UUID orderId) {
    }

    record QuoteView(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                     Instant validUntil, String terms,
                     java.time.LocalDate requestedDeliveryDate, boolean legacy, List<LineView> lines,
                     List<FeeView> fees, boolean priced, Totals proposed, Totals accepted,
                     BigDecimal proposedTotal, BigDecimal acceptedTotal,
                     Instant sentAt, UUID sentBy, Instant respondedAt,
                     UUID respondedBy, String customerFeedback, String cancellationReason,
                     ConvertedOrder convertedOrder, Instant convertedAt, List<Transition> history,
                     Instant createdAt, String createdBy, long version, String customerName, String customerCode,
                     String sentByName, String respondedByName, boolean priceReviewPending,
                     PriceReviewView priceReview, PriceCheckView priceCheck, Integer plannedDeliveryBatches,
                     String deliveryProvinceCode, String deliveryProvinceName, UUID deliveryAddressId,
                     DeliveryAddressView deliveryAddress, UUID originWarehouseId, String originWarehouseName,
                     boolean shippingFeeDerived, FreightView freight, UUID projectId, String projectName,
                     boolean noProject, boolean revising, String revisionCause, String revisionNote,
                     List<PendingMergeAsk> pendingMergeAsks, SupplementView supplement,
                     ShippingFeeDetail shippingFeeDetail, int pendingMergeAskCount,
                     List<BaseQuotePendingMergeAsk> baseQuotePendingMergeAsks, RequotedFromView requotedFrom) {

        public QuoteView {
            pendingMergeAsks = pendingMergeAsks == null ? List.of() : List.copyOf(pendingMergeAsks);
            baseQuotePendingMergeAsks = baseQuotePendingMergeAsks == null ? List.of()
                    : List.copyOf(baseQuotePendingMergeAsks);
        }

        /** Without where it was drawn up again from (B3.1): a quote drawn up afresh, or a test. */
        public QuoteView(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                         Instant validUntil, String terms, java.time.LocalDate requestedDeliveryDate, boolean legacy,
                         List<LineView> lines, List<FeeView> fees, boolean priced, Totals proposed, Totals accepted,
                         BigDecimal proposedTotal, BigDecimal acceptedTotal, Instant sentAt, UUID sentBy,
                         Instant respondedAt, UUID respondedBy, String customerFeedback, String cancellationReason,
                         ConvertedOrder convertedOrder, Instant convertedAt, List<Transition> history,
                         Instant createdAt, String createdBy, long version, String customerName, String customerCode,
                         String sentByName, String respondedByName, boolean priceReviewPending,
                         PriceReviewView priceReview, PriceCheckView priceCheck, Integer plannedDeliveryBatches,
                         String deliveryProvinceCode, String deliveryProvinceName, UUID deliveryAddressId,
                         DeliveryAddressView deliveryAddress, UUID originWarehouseId, String originWarehouseName,
                         boolean shippingFeeDerived, FreightView freight, UUID projectId, String projectName,
                         boolean noProject, boolean revising, String revisionCause, String revisionNote,
                         List<PendingMergeAsk> pendingMergeAsks, SupplementView supplement,
                         ShippingFeeDetail shippingFeeDetail, int pendingMergeAskCount,
                         List<BaseQuotePendingMergeAsk> baseQuotePendingMergeAsks) {
            this(id, quoteNumber, customerId, status, revision, validUntil, terms, requestedDeliveryDate, legacy, lines,
                    fees, priced, proposed, accepted, proposedTotal, acceptedTotal, sentAt, sentBy, respondedAt,
                    respondedBy, customerFeedback, cancellationReason, convertedOrder, convertedAt, history, createdAt,
                    createdBy, version, customerName, customerCode, sentByName, respondedByName, priceReviewPending,
                    priceReview, priceCheck, plannedDeliveryBatches, deliveryProvinceCode, deliveryProvinceName,
                    deliveryAddressId, deliveryAddress, originWarehouseId, originWarehouseName, shippingFeeDerived,
                    freight, projectId, projectName, noProject, revising, revisionCause, revisionNote,
                    pendingMergeAsks, supplement, shippingFeeDetail, pendingMergeAskCount, baseQuotePendingMergeAsks,
                    null);
        }

        /** Without the asks waiting on a supplement's base quote (audit Q2): a standard quote, or a test. */
        public QuoteView(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                         Instant validUntil, String terms, java.time.LocalDate requestedDeliveryDate, boolean legacy,
                         List<LineView> lines, List<FeeView> fees, boolean priced, Totals proposed, Totals accepted,
                         BigDecimal proposedTotal, BigDecimal acceptedTotal, Instant sentAt, UUID sentBy,
                         Instant respondedAt, UUID respondedBy, String customerFeedback, String cancellationReason,
                         ConvertedOrder convertedOrder, Instant convertedAt, List<Transition> history,
                         Instant createdAt, String createdBy, long version, String customerName, String customerCode,
                         String sentByName, String respondedByName, boolean priceReviewPending,
                         PriceReviewView priceReview, PriceCheckView priceCheck, Integer plannedDeliveryBatches,
                         String deliveryProvinceCode, String deliveryProvinceName, UUID deliveryAddressId,
                         DeliveryAddressView deliveryAddress, UUID originWarehouseId, String originWarehouseName,
                         boolean shippingFeeDerived, FreightView freight, UUID projectId, String projectName,
                         boolean noProject, boolean revising, String revisionCause, String revisionNote,
                         List<PendingMergeAsk> pendingMergeAsks, SupplementView supplement,
                         ShippingFeeDetail shippingFeeDetail, int pendingMergeAskCount) {
            this(id, quoteNumber, customerId, status, revision, validUntil, terms, requestedDeliveryDate, legacy, lines,
                    fees, priced, proposed, accepted, proposedTotal, acceptedTotal, sentAt, sentBy, respondedAt,
                    respondedBy, customerFeedback, cancellationReason, convertedOrder, convertedAt, history, createdAt,
                    createdBy, version, customerName, customerCode, sentByName, respondedByName, priceReviewPending,
                    priceReview, priceCheck, plannedDeliveryBatches, deliveryProvinceCode, deliveryProvinceName,
                    deliveryAddressId, deliveryAddress, originWarehouseId, originWarehouseName, shippingFeeDerived,
                    freight, projectId, projectName, noProject, revising, revisionCause, revisionNote,
                    pendingMergeAsks, supplement, shippingFeeDetail, pendingMergeAskCount, List.of());
        }

        /** With the count of merge asks waiting read off the list shown (owner decision 2026-12-04, Q7). */
        public QuoteView(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                         Instant validUntil, String terms, java.time.LocalDate requestedDeliveryDate, boolean legacy,
                         List<LineView> lines, List<FeeView> fees, boolean priced, Totals proposed, Totals accepted,
                         BigDecimal proposedTotal, BigDecimal acceptedTotal, Instant sentAt, UUID sentBy,
                         Instant respondedAt, UUID respondedBy, String customerFeedback, String cancellationReason,
                         ConvertedOrder convertedOrder, Instant convertedAt, List<Transition> history,
                         Instant createdAt, String createdBy, long version, String customerName, String customerCode,
                         String sentByName, String respondedByName, boolean priceReviewPending,
                         PriceReviewView priceReview, PriceCheckView priceCheck, Integer plannedDeliveryBatches,
                         String deliveryProvinceCode, String deliveryProvinceName, UUID deliveryAddressId,
                         DeliveryAddressView deliveryAddress, UUID originWarehouseId, String originWarehouseName,
                         boolean shippingFeeDerived, FreightView freight, UUID projectId, String projectName,
                         boolean noProject, boolean revising, String revisionCause, String revisionNote,
                         List<PendingMergeAsk> pendingMergeAsks, SupplementView supplement,
                         ShippingFeeDetail shippingFeeDetail) {
            this(id, quoteNumber, customerId, status, revision, validUntil, terms, requestedDeliveryDate, legacy, lines,
                    fees, priced, proposed, accepted, proposedTotal, acceptedTotal, sentAt, sentBy, respondedAt,
                    respondedBy, customerFeedback, cancellationReason, convertedOrder, convertedAt, history, createdAt,
                    createdBy, version, customerName, customerCode, sentByName, respondedByName, priceReviewPending,
                    priceReview, priceCheck, plannedDeliveryBatches, deliveryProvinceCode, deliveryProvinceName,
                    deliveryAddressId, deliveryAddress, originWarehouseId, originWarehouseName, shippingFeeDerived,
                    freight, projectId, projectName, noProject, revising, revisionCause, revisionNote,
                    pendingMergeAsks, supplement, shippingFeeDetail, pendingMergeAsks == null ? 0 : pendingMergeAsks.size());
        }

        /** Without the shipping fee detail (pricing plan 2026-12-03 section 2). */
        public QuoteView(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                         Instant validUntil, String terms, java.time.LocalDate requestedDeliveryDate, boolean legacy,
                         List<LineView> lines, List<FeeView> fees, boolean priced, Totals proposed, Totals accepted,
                         BigDecimal proposedTotal, BigDecimal acceptedTotal, Instant sentAt, UUID sentBy,
                         Instant respondedAt, UUID respondedBy, String customerFeedback, String cancellationReason,
                         ConvertedOrder convertedOrder, Instant convertedAt, List<Transition> history,
                         Instant createdAt, String createdBy, long version, String customerName, String customerCode,
                         String sentByName, String respondedByName, boolean priceReviewPending,
                         PriceReviewView priceReview, PriceCheckView priceCheck, Integer plannedDeliveryBatches,
                         String deliveryProvinceCode, String deliveryProvinceName, UUID deliveryAddressId,
                         DeliveryAddressView deliveryAddress, UUID originWarehouseId, String originWarehouseName,
                         boolean shippingFeeDerived, FreightView freight, UUID projectId, String projectName,
                         boolean noProject, boolean revising, String revisionCause, String revisionNote,
                         List<PendingMergeAsk> pendingMergeAsks, SupplementView supplement) {
            this(id, quoteNumber, customerId, status, revision, validUntil, terms, requestedDeliveryDate, legacy, lines,
                    fees, priced, proposed, accepted, proposedTotal, acceptedTotal, sentAt, sentBy, respondedAt,
                    respondedBy, customerFeedback, cancellationReason, convertedOrder, convertedAt, history, createdAt,
                    createdBy, version, customerName, customerCode, sentByName, respondedByName, priceReviewPending,
                    priceReview, priceCheck, plannedDeliveryBatches, deliveryProvinceCode, deliveryProvinceName,
                    deliveryAddressId, deliveryAddress, originWarehouseId, originWarehouseName, shippingFeeDerived,
                    freight, projectId, projectName, noProject, revising, revisionCause, revisionNote,
                    pendingMergeAsks, supplement, null);
        }

        /** A standard quote's view: no supplement facts (flow audit 2026-12-03 §6). */
        public QuoteView(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                         Instant validUntil, String terms, java.time.LocalDate requestedDeliveryDate, boolean legacy,
                         List<LineView> lines, List<FeeView> fees, boolean priced, Totals proposed, Totals accepted,
                         BigDecimal proposedTotal, BigDecimal acceptedTotal, Instant sentAt, UUID sentBy,
                         Instant respondedAt, UUID respondedBy, String customerFeedback, String cancellationReason,
                         ConvertedOrder convertedOrder, Instant convertedAt, List<Transition> history,
                         Instant createdAt, String createdBy, long version, String customerName, String customerCode,
                         String sentByName, String respondedByName, boolean priceReviewPending,
                         PriceReviewView priceReview, PriceCheckView priceCheck, Integer plannedDeliveryBatches,
                         String deliveryProvinceCode, String deliveryProvinceName, UUID deliveryAddressId,
                         DeliveryAddressView deliveryAddress, UUID originWarehouseId, String originWarehouseName,
                         boolean shippingFeeDerived, FreightView freight, UUID projectId, String projectName,
                         boolean noProject, boolean revising, String revisionCause, String revisionNote,
                         List<PendingMergeAsk> pendingMergeAsks) {
            this(id, quoteNumber, customerId, status, revision, validUntil, terms, requestedDeliveryDate, legacy, lines,
                    fees, priced, proposed, accepted, proposedTotal, acceptedTotal, sentAt, sentBy, respondedAt,
                    respondedBy, customerFeedback, cancellationReason, convertedOrder, convertedAt, history, createdAt,
                    createdBy, version, customerName, customerCode, sentByName, respondedByName, priceReviewPending,
                    priceReview, priceCheck, plannedDeliveryBatches, deliveryProvinceCode, deliveryProvinceName,
                    deliveryAddressId, deliveryAddress, originWarehouseId, originWarehouseName, shippingFeeDerived,
                    freight, projectId, projectName, noProject, revising, revisionCause, revisionNote, pendingMergeAsks, null);
        }

        /** Without the merge asks waiting on it (flow audit 2026-12-03 §4.4). */
        public QuoteView(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                         Instant validUntil, String terms, java.time.LocalDate requestedDeliveryDate, boolean legacy,
                         List<LineView> lines, List<FeeView> fees, boolean priced, Totals proposed, Totals accepted,
                         BigDecimal proposedTotal, BigDecimal acceptedTotal, Instant sentAt, UUID sentBy,
                         Instant respondedAt, UUID respondedBy, String customerFeedback, String cancellationReason,
                         ConvertedOrder convertedOrder, Instant convertedAt, List<Transition> history,
                         Instant createdAt, String createdBy, long version, String customerName, String customerCode,
                         String sentByName, String respondedByName, boolean priceReviewPending,
                         PriceReviewView priceReview, PriceCheckView priceCheck, Integer plannedDeliveryBatches,
                         String deliveryProvinceCode, String deliveryProvinceName, UUID deliveryAddressId,
                         DeliveryAddressView deliveryAddress, UUID originWarehouseId, String originWarehouseName,
                         boolean shippingFeeDerived, FreightView freight, UUID projectId, String projectName,
                         boolean noProject, boolean revising, String revisionCause, String revisionNote) {
            this(id, quoteNumber, customerId, status, revision, validUntil, terms, requestedDeliveryDate, legacy, lines,
                    fees, priced, proposed, accepted, proposedTotal, acceptedTotal, sentAt, sentBy, respondedAt,
                    respondedBy, customerFeedback, cancellationReason, convertedOrder, convertedAt, history, createdAt,
                    createdBy, version, customerName, customerCode, sentByName, respondedByName, priceReviewPending,
                    priceReview, priceCheck, plannedDeliveryBatches, deliveryProvinceCode, deliveryProvinceName,
                    deliveryAddressId, deliveryAddress, originWarehouseId, originWarehouseName, shippingFeeDerived,
                    freight, projectId, projectName, noProject, revising, revisionCause, revisionNote, List.of());
        }

        /** Without the project and the revision (flow audit 2026-12-03 §2, §5). */
        public QuoteView(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                         Instant validUntil, String terms, java.time.LocalDate requestedDeliveryDate, boolean legacy,
                         List<LineView> lines, List<FeeView> fees, boolean priced, Totals proposed, Totals accepted,
                         BigDecimal proposedTotal, BigDecimal acceptedTotal, Instant sentAt, UUID sentBy,
                         Instant respondedAt, UUID respondedBy, String customerFeedback, String cancellationReason,
                         ConvertedOrder convertedOrder, Instant convertedAt, List<Transition> history,
                         Instant createdAt, String createdBy, long version, String customerName, String customerCode,
                         String sentByName, String respondedByName, boolean priceReviewPending,
                         PriceReviewView priceReview, PriceCheckView priceCheck, Integer plannedDeliveryBatches,
                         String deliveryProvinceCode, String deliveryProvinceName, UUID deliveryAddressId,
                         DeliveryAddressView deliveryAddress, UUID originWarehouseId, String originWarehouseName,
                         boolean shippingFeeDerived, FreightView freight) {
            this(id, quoteNumber, customerId, status, revision, validUntil, terms, requestedDeliveryDate, legacy, lines,
                    fees, priced, proposed, accepted, proposedTotal, acceptedTotal, sentAt, sentBy, respondedAt,
                    respondedBy, customerFeedback, cancellationReason, convertedOrder, convertedAt, history, createdAt,
                    createdBy, version, customerName, customerCode, sentByName, respondedByName, priceReviewPending,
                    priceReview, priceCheck, plannedDeliveryBatches, deliveryProvinceCode, deliveryProvinceName,
                    deliveryAddressId, deliveryAddress, originWarehouseId, originWarehouseName, shippingFeeDerived,
                    freight, null, null, false, false, null, null);
        }

        /** Without the delivery address, the origin warehouse and the freight (VC-7, VC-9). */
        public QuoteView(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                         Instant validUntil, String terms, java.time.LocalDate requestedDeliveryDate, boolean legacy,
                         List<LineView> lines, List<FeeView> fees, boolean priced, Totals proposed, Totals accepted,
                         BigDecimal proposedTotal, BigDecimal acceptedTotal, Instant sentAt, UUID sentBy,
                         Instant respondedAt, UUID respondedBy, String customerFeedback, String cancellationReason,
                         ConvertedOrder convertedOrder, Instant convertedAt, List<Transition> history,
                         Instant createdAt, String createdBy, long version, String customerName, String customerCode,
                         String sentByName, String respondedByName, boolean priceReviewPending,
                         PriceReviewView priceReview, PriceCheckView priceCheck, Integer plannedDeliveryBatches,
                         String deliveryProvinceCode, String deliveryProvinceName) {
            this(id, quoteNumber, customerId, status, revision, validUntil, terms, requestedDeliveryDate, legacy, lines,
                    fees, priced, proposed, accepted, proposedTotal, acceptedTotal, sentAt, sentBy, respondedAt,
                    respondedBy, customerFeedback, cancellationReason, convertedOrder, convertedAt, history, createdAt,
                    createdBy, version, customerName, customerCode, sentByName, respondedByName, priceReviewPending,
                    priceReview, priceCheck, plannedDeliveryBatches, deliveryProvinceCode, deliveryProvinceName, null,
                    null, null, null, false, null);
        }

        /** Without the delivery plan (QF). */
        public QuoteView(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                         Instant validUntil, String terms, java.time.LocalDate requestedDeliveryDate, boolean legacy,
                         List<LineView> lines, List<FeeView> fees, boolean priced, Totals proposed, Totals accepted,
                         BigDecimal proposedTotal, BigDecimal acceptedTotal, Instant sentAt, UUID sentBy,
                         Instant respondedAt, UUID respondedBy, String customerFeedback, String cancellationReason,
                         ConvertedOrder convertedOrder, Instant convertedAt, List<Transition> history,
                         Instant createdAt, String createdBy, long version, String customerName, String customerCode,
                         String sentByName, String respondedByName, boolean priceReviewPending,
                         PriceReviewView priceReview, PriceCheckView priceCheck) {
            this(id, quoteNumber, customerId, status, revision, validUntil, terms, requestedDeliveryDate, legacy, lines,
                    fees, priced, proposed, accepted, proposedTotal, acceptedTotal, sentAt, sentBy, respondedAt,
                    respondedBy, customerFeedback, cancellationReason, convertedOrder, convertedAt, history, createdAt,
                    createdBy, version, customerName, customerCode, sentByName, respondedByName, priceReviewPending,
                    priceReview, priceCheck, null, null, null);
        }

        /** Without the price review (14 BR-10). */
        public QuoteView(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                         Instant validUntil, String terms, java.time.LocalDate requestedDeliveryDate, boolean legacy,
                         List<LineView> lines, List<FeeView> fees, boolean priced, Totals proposed, Totals accepted,
                         BigDecimal proposedTotal, BigDecimal acceptedTotal, Instant sentAt, UUID sentBy,
                         Instant respondedAt, UUID respondedBy, String customerFeedback, String cancellationReason,
                         ConvertedOrder convertedOrder, Instant convertedAt, List<Transition> history,
                         Instant createdAt, String createdBy, long version, String customerName, String customerCode,
                         String sentByName, String respondedByName) {
            this(id, quoteNumber, customerId, status, revision, validUntil, terms, requestedDeliveryDate, legacy, lines,
                    fees, priced, proposed, accepted, proposedTotal, acceptedTotal, sentAt, sentBy, respondedAt,
                    respondedBy, customerFeedback, cancellationReason, convertedOrder, convertedAt, history, createdAt,
                    createdBy, version, customerName, customerCode, sentByName, respondedByName, false, null, null);
        }

        /** Without the names beside the ids: a view drawn for a paper, or a test. */
        public QuoteView(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                         Instant validUntil, String terms, java.time.LocalDate requestedDeliveryDate, boolean legacy,
                         List<LineView> lines, List<FeeView> fees, boolean priced, Totals proposed, Totals accepted,
                         BigDecimal proposedTotal, BigDecimal acceptedTotal, Instant sentAt, UUID sentBy,
                         Instant respondedAt, UUID respondedBy, String customerFeedback, String cancellationReason,
                         ConvertedOrder convertedOrder, Instant convertedAt, List<Transition> history,
                         Instant createdAt, String createdBy, long version) {
            this(id, quoteNumber, customerId, status, revision, validUntil, terms, requestedDeliveryDate, legacy, lines,
                    fees, priced, proposed, accepted, proposedTotal, acceptedTotal, sentAt, sentBy, respondedAt,
                    respondedBy, customerFeedback, cancellationReason, convertedOrder, convertedAt, history, createdAt,
                    createdBy, version, null, null, null, null, false, null, null);
        }
    }

    /** VC-7: the delivery address snapshot of a quote, as the customer sees and accepts it. */
    record DeliveryAddressView(String recipientName, String phone, String line1, String line2, String wardCode,
                               String wardName, String provinceCode, String provinceName, String countryCode,
                               String postalCode, BigDecimal latitude, BigDecimal longitude, String geoSource) {
    }

    /**
     * VC-2, HOP-DONG-API §3.3 Q2: the newest shipping estimate of the quote beside its fee - staff only.
     *
     * @param matchesOffer whether it was estimated for exactly the offer as it stands (a send needs one that is)
     * @param suggestedFee what the fee by distance suggests; null when not priced
     * @param fee          the SHIPPING_FEE amount of the offer now, 0 for none
     */
    record FreightView(UUID estimateId, boolean matchesOffer, BigDecimal suggestedFee, BigDecimal fee,
                       Instant computedAt, String computedByName) {
    }

    /**
     * The shipping fee by distance band x m3 (pricing plan 2026-12-03 section 2.1; owner decision Q3: the customer sees
     * it): per delivery batch the m3, the band and the fee, under the policy version it was priced with. Sales see the
     * newest estimate; the customer the one kept when the offer was last sent. Never the vehicle budget (Q2).
     *
     * @param status       {@code ROAD}, {@code BAND_BY_HAND} (priced), or why not: {@code NO_ORIGIN},
     *                     {@code NO_DESTINATION}, {@code UNAVAILABLE}, {@code NOTHING_ESTIMABLE}
     * @param km           the road distance priced, one decimal; null unless {@code ROAD}
     * @param distanceFee  the sum of the batches' fees, excl. VAT: what the shipping fee is suggested to be (Sales may
     *                     change it, 14 BR-20); null when nothing was priced
     * @param shippingFee  the quote's SHIPPING_FEE now (for the customer, as last sent); 0 for none
     * @param sent         whether this is the figure kept when the offer was sent (false: Sales' newest estimate)
     * @param unmeasuredSkus SKUs whose carton cannot be measured (status {@code INCOMPLETE}, item 5)
     * @param roundingDifference {@code shippingFee - distanceFee}: what the per-carton surcharges, rounded up, charge
     *                     above the fee computed (item 11); null when nothing was priced
     */
    record ShippingFeeDetail(int revision, boolean sent, UUID policyId, int policyVersionNo,
                             String status, BigDecimal km, String bandCode, boolean bandChosenByHand,
                             List<ShippingFeeBatch> batches, BigDecimal distanceFee, BigDecimal shippingFee,
                             Instant computedAt, List<String> unmeasuredSkus, BigDecimal roundingDifference) {
    }

    /**
     * One delivery batch priced: its m3, the band's drop fee, the m3 part, the extra-km part, and its fee; {@code
     * chargedFee} what the offer's surcharges charge for it (item 11), null when the fee was not derived from them.
     */
    record ShippingFeeBatch(int batchNo, BigDecimal volumeM3, BigDecimal dropFee, BigDecimal volumeFee,
                            BigDecimal extraKmFee, BigDecimal subtotal, boolean minimumApplied, BigDecimal fee,
                            BigDecimal chargedFee) {
    }

    /**
     * B2.3 (KE-HOACH 3.5, BR-Q10): one price break of a line against its band, as Sales may read it - never the cost,
     * a margin or a percent, and BELOW_COST read as BELOW_FLOOR.
     *
     * @param unitPrice          its price of one unit; null for a line not priced yet
     * @param floorUnitPrice     the floor of one unit; null without a band
     * @param suggestedUnitPrice the suggested price of one unit; null without a band
     * @param costValidUntil     the last day of the cost it was read from; null without one, and on a snapshot
     * @param verdict            {@code AT_OR_ABOVE_SUGGESTED}, {@code DISCRETION}, {@code BELOW_FLOOR}, {@code NO_COST},
     *                           {@code COST_EXPIRED}, {@code BELOW_LOWEST_BREAK} or {@code NOT_PRICED}
     * @param needsApproval      below the floor: the send waits for the Sales Manager
     */
    record PriceCheckTier(int minQuantity, BigDecimal unitPrice, BigDecimal floorUnitPrice,
                          BigDecimal suggestedUnitPrice, java.time.LocalDate costValidUntil, String verdict,
                          boolean needsApproval) {
    }

    /** One line's breaks as measured; {@code needsApproval} when one of them does. */
    record PriceCheckLine(int lineNo, String sku, int cartons, boolean needsApproval, List<PriceCheckTier> tiers) {
    }

    /**
     * B2.3: a quote's prices against their bands.
     *
     * @param needsApproval whether sending it would hold it for the Sales Manager
     * @param ready         whether every break has a cost to measure it by (else the send is QUOTE_PRICING_NOT_READY)
     * @param snapshot      true when read from the bands the quote was sent (or sent for review) with, false when worked
     *                      out now from the costs and policy in force
     */
    record PriceCheckView(boolean needsApproval, boolean ready, boolean snapshot, List<PriceCheckLine> lines,
                          List<PlateFeeCheck> plateFees) {
    }

    /**
     * B2.5 (KE-HOACH 3.11.5, 3.11.8): one SKU's plate fee as Sales read it - never a cost: the plates' cost is shown only
     * as the floor and the prefill (R5).
     *
     * @param decision      {@code REQUIRED}, {@code REFUSED} or {@code NOT_READY}
     * @param reason        {@code PlateFeeRule.Reason}; null when read from what the quote was sent with
     * @param floorAmount   below it the fee waits for the Sales Manager; null unless required
     * @param prefillAmount what the fee starts from when left empty; null unless required on a draft
     * @param amount        the fee on the quote; null when none
     * @param verdict       {@code AT_OR_ABOVE_SUGGESTED} or {@code BELOW_FLOOR}; null with no fee to measure
     * @param plateStatus   the set's status ({@code NOT_MADE}, {@code IN_USE}, {@code RETIRED}); null when sent
     * @param keepUntil     the last day the set is kept; null when nothing limits it by days, or when sent
     */
    record PlateFeeCheck(String sku, String decision, String reason, BigDecimal floorAmount, BigDecimal prefillAmount,
                         BigDecimal amount, String verdict, boolean needsApproval, String cause, String plateStatus,
                         java.time.LocalDate keepUntil) {
    }

    /**
     * B2.3: one submission of the quote's prices to the Sales Manager, as Sales may read it.
     *
     * @param outcome  {@code PENDING}, {@code APPROVED}, {@code REJECTED} or {@code WITHDRAWN} (by Sales, or by the
     *                 quote's cancellation)
     * @param dueAt    when the Sales Manager should have answered
     * @param reason   why it was rejected; the approver's note only when they chose to show it to Sales; null otherwise
     * @param lines    every break as submitted - a cost or policy changed since does not alter it
     */
    record PriceReviewView(UUID id, int revision, String outcome, Instant submittedAt, UUID submittedBy,
                           String submittedByName, Instant dueAt, Instant decidedAt, UUID decidedBy,
                           String decidedByName, String reason, List<PriceCheckLine> lines) {
    }

    /**
     * B2.3 (KE-HOACH 3.8): one break of the review as the Sales Manager weighs it - with its cost and margins, which Sales
     * never read ({@code sales-quote-price-approvals:APPROVE}).
     *
     * <p>The figures are those of {@link PriceReviewMargins#figuresAt}; the submitted ones stand beside them.</p>
     *
     * @param marginOnPrice       {@code (price - cost) / price}, percent to two decimals
     * @param marginAmount        {@code price - cost} per unit
     * @param submittedUnitCost   the cost the break was submitted with; null on a review submitted without the break
     * @param submittedFloorPrice the floor it was submitted with
     * @param submittedZone       the zone it was submitted in
     */
    record MarginLine(int lineNo, String sku, int minCartons, BigDecimal price, BigDecimal unitCost,
                      BigDecimal floorPrice, BigDecimal suggestedPrice,
                      BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent, String layer,
                      BigDecimal marginOnPrice, BigDecimal marginAmount, String zone, BigDecimal submittedUnitCost,
                      BigDecimal submittedFloorPrice, String submittedZone) {
    }

    /**
     * B2.3, D1: the review of a quote with every break's cost and margin.
     *
     * @param figuresAt {@code NOW} (a waiting review: what approving would freeze), {@code APPROVAL} (what it was
     *                  approved on) or {@code SUBMISSION} (rejected, withdrawn, or waiting with a break that has no
     *                  cost now)
     * @param ready     false while a waiting review has a break or a plate fee with no cost to measure it by now:
     *                  approving is refused until it has one
     * @param belowCost whether a break of the figures shown is under its cost: approving needs a note
     */
    record PriceReviewMargins(UUID quoteId, UUID reviewId, int revision, String outcome, String figuresAt,
                              boolean ready, boolean belowCost, Instant dueAt, List<MarginLine> lines,
                              List<PlateFeeMargin> plateFees) {
    }

    /**
     * B2.5: a plate fee of the review as submitted, for the Sales Manager - its amount against what the plates cost,
     * the floor (KE-HOACH 3.11.5).
     *
     * @param zone           {@code AT_OR_ABOVE_SUGGESTED} or {@code BELOW_FLOOR}
     * @param makings        SOAT-CODE-13 N3: the makings the fee charges in the figures shown - of now while the review
     *                       waits (another order may have taken one over since), else those the quote holds
     * @param makingsChanged while the review waits with the figures of now: whether those makings differ from the ones
     *                       the quote was submitted with (a typed fee is kept as typed, so the manager weighs it); else
     *                       null
     */
    record PlateFeeMargin(int lineNo, String sku, BigDecimal price, BigDecimal plateCost, String zone,
                          BigDecimal submittedPlateCost, String submittedZone, List<PlateMakingMargin> makings,
                          Boolean makingsChanged) {
    }

    /** One making a plate fee charges, for the Sales Manager: the set, why it is made, what it costs (N3). */
    record PlateMakingMargin(UUID plateSetId, String cause, BigDecimal cost) {
    }

    /**
     * R5-2: a row tells quotes apart without opening each.
     *
     * @param total         VND with VAT of the offer the reader is shown, as the quote's own view adds it up: the
     *                      accepted total once accepted, else the proposed one; null while a part is not priced
     * @param lineCount     lines on that offer
     * @param firstItemName the design name of its first line, else that line's SKU; null for an offer with no line
     * @param customerName  the customer's name, read for the whole page at once (the list named no customer, and a
     *                      screen looked each one up per row)
     * @param customerCode  the customer's code
     * @param convertedOrderNumber the number of the order {@code convertedOrderId} names; null when there is none, and
     *                      on the customer's copy while that order is a DRAFT (17 §5.2, as the quote's own view)
     * @param priceReviewPending 14 BR-10: the draft waits for the Sales Manager to approve its prices; false on the
     *                      customer's copy
     * @param convertedOrderStatus the status of that order now, read in the statement that reads its number, so a list
     *                      tells a converted quote whose order is under way from one whose order was cancelled without
     *                      opening each; null exactly when {@code convertedOrderNumber} is
     * @param projectId     flow audit 2026-12-03 §2: the design project; null on a legacy quote ({@code noProject})
     * @param projectName   its name, read once for the page
     * @param kind          STANDARD or SUPPLEMENT (flow audit 2026-12-03 §6)
     * @param baseQuoteId   a supplement's base quote; null for a standard quote
     * @param pendingMergeAskCount owner decision 2026-12-04 (Q7): the merge asks waiting that stop a DRAFT row being
     *                      sent or its prices approved, as {@link QuoteView#pendingMergeAskCount}; 0 for any other
     *                      status and on the customer's copy
     */
    record Row(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
               Instant validUntil, Instant sentAt, UUID convertedOrderId, Instant createdAt, long version,
               BigDecimal total, Integer lineCount, String firstItemName, String customerName, String customerCode,
               String convertedOrderNumber, boolean priceReviewPending, OrderStatus convertedOrderStatus,
               UUID projectId, String projectName, boolean noProject, String kind, UUID baseQuoteId,
               int pendingMergeAskCount) {

        /** With no merge ask counted. */
        public Row(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                   Instant validUntil, Instant sentAt, UUID convertedOrderId, Instant createdAt, long version,
                   BigDecimal total, Integer lineCount, String firstItemName, String customerName, String customerCode,
                   String convertedOrderNumber, boolean priceReviewPending, OrderStatus convertedOrderStatus,
                   UUID projectId, String projectName, boolean noProject, String kind, UUID baseQuoteId) {
            this(id, quoteNumber, customerId, status, revision, validUntil, sentAt, convertedOrderId, createdAt,
                    version, total, lineCount, firstItemName, customerName, customerCode, convertedOrderNumber,
                    priceReviewPending, convertedOrderStatus, projectId, projectName, noProject, kind, baseQuoteId, 0);
        }

        public Row(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                   Instant validUntil, Instant sentAt, UUID convertedOrderId, Instant createdAt, long version,
                   BigDecimal total, Integer lineCount, String firstItemName, String customerName, String customerCode,
                   String convertedOrderNumber, boolean priceReviewPending, OrderStatus convertedOrderStatus,
                   UUID projectId, String projectName, boolean noProject) {
            this(id, quoteNumber, customerId, status, revision, validUntil, sentAt, convertedOrderId, createdAt,
                    version, total, lineCount, firstItemName, customerName, customerCode, convertedOrderNumber,
                    priceReviewPending, convertedOrderStatus, projectId, projectName, noProject, "STANDARD", null);
        }

        public Row(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                   Instant validUntil, Instant sentAt, UUID convertedOrderId, Instant createdAt, long version,
                   BigDecimal total, Integer lineCount, String firstItemName, String customerName, String customerCode,
                   String convertedOrderNumber, boolean priceReviewPending, OrderStatus convertedOrderStatus) {
            this(id, quoteNumber, customerId, status, revision, validUntil, sentAt, convertedOrderId, createdAt,
                    version, total, lineCount, firstItemName, customerName, customerCode, convertedOrderNumber,
                    priceReviewPending, convertedOrderStatus, null, null, false);
        }

        public Row(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                   Instant validUntil, Instant sentAt, UUID convertedOrderId, Instant createdAt, long version,
                   BigDecimal total, Integer lineCount, String firstItemName, String customerName, String customerCode,
                   String convertedOrderNumber, boolean priceReviewPending) {
            this(id, quoteNumber, customerId, status, revision, validUntil, sentAt, convertedOrderId, createdAt,
                    version, total, lineCount, firstItemName, customerName, customerCode, convertedOrderNumber,
                    priceReviewPending, null);
        }

        public Row(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                   Instant validUntil, Instant sentAt, UUID convertedOrderId, Instant createdAt, long version,
                   BigDecimal total, Integer lineCount, String firstItemName, String customerName, String customerCode,
                   String convertedOrderNumber) {
            this(id, quoteNumber, customerId, status, revision, validUntil, sentAt, convertedOrderId, createdAt,
                    version, total, lineCount, firstItemName, customerName, customerCode, convertedOrderNumber, false,
                    null);
        }

        public Row(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                   Instant validUntil, Instant sentAt, UUID convertedOrderId, Instant createdAt, long version,
                   BigDecimal total, Integer lineCount, String firstItemName) {
            this(id, quoteNumber, customerId, status, revision, validUntil, sentAt, convertedOrderId, createdAt,
                    version, total, lineCount, firstItemName, null, null, null, false, null);
        }

        public Row(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                   Instant validUntil, Instant sentAt, UUID convertedOrderId, Instant createdAt, long version) {
            this(id, quoteNumber, customerId, status, revision, validUntil, sentAt, convertedOrderId, createdAt,
                    version, null, null, null, null, null, null, false, null);
        }
    }

    /**
     * @param priceReviewPendingOnly 14 BR-10: only drafts waiting for their prices to be approved - the Sales Manager's queue
     * @param responsibleCustomers   only the quotes of these customers (role screens Q-1, {@code responsibleToMe}: the
     *                               customers the caller owns or covers today, QUYET-DINH B4); null is any customer,
     *                               empty is none - nothing is read
     * @param validUntilTo           only the quotes valid until that business day or earlier (the "expiring" tile:
     *                               {@code validUntil <= validUntilTo}); null is no bound
     * @param projectId              only the quotes of this design project (flow audit 2026-12-03 §2.3); null is any
     * @param legacyOnly             only the quotes with no project (legacy)
     */
    record Criteria(UUID customerId, List<QuoteStatus> statuses, String search, int page, int size, String sort,
                    boolean priceReviewPendingOnly, java.util.Set<UUID> responsibleCustomers,
                    java.time.LocalDate validUntilTo, UUID projectId, boolean legacyOnly) {

        public Criteria {
            responsibleCustomers = responsibleCustomers == null ? null : java.util.Set.copyOf(responsibleCustomers);
        }

        public Criteria(UUID customerId, List<QuoteStatus> statuses, String search, int page, int size, String sort,
                        boolean priceReviewPendingOnly, java.util.Set<UUID> responsibleCustomers,
                        java.time.LocalDate validUntilTo) {
            this(customerId, statuses, search, page, size, sort, priceReviewPendingOnly, responsibleCustomers,
                    validUntilTo, null, false);
        }

        public Criteria(UUID customerId, List<QuoteStatus> statuses, String search, int page, int size, String sort,
                        boolean priceReviewPendingOnly) {
            this(customerId, statuses, search, page, size, sort, priceReviewPendingOnly, null, null);
        }

        public Criteria(UUID customerId, List<QuoteStatus> statuses, String search, int page, int size, String sort) {
            this(customerId, statuses, search, page, size, sort, false);
        }

        /** Whether the caller asked for their customers and answers for none: the list is empty without a read. */
        boolean reachesNoCustomer() {
            return responsibleCustomers != null && responsibleCustomers.isEmpty();
        }
    }

    /**
     * How many quotes the list would hold under each status, for the list's status tabs.
     *
     * @param byStatus           every {@link QuoteStatus}, zero included, counted by the status the list shows the
     *                           reader: a SENT quote past its validity under EXPIRED, and to a customer a revision Sales
     *                           are writing under CHANGES_REQUESTED, as {@link #list} reads them
     * @param total              the sum of {@code byStatus}: the list's own total under the same criteria
     * @param priceReviewPending 14 BR-10: of those, the drafts waiting for the Sales Manager to approve their prices;
     *                           always 0 to a customer, who never sees a draft
     */
    record StatusCounts(Map<QuoteStatus, Long> byStatus, long total, long priceReviewPending) {
    }

    /**
     * @param cartons per line id; a line not named is accepted at its proposed cartons, and a line named must name them
     *                (VC-16)
     */
    record Acceptance(long version, Map<UUID, Integer> cartons) {
    }

    /**
     * @param shippingAddressId VC-8: on a quote with a delivery address, absent or that address's book entry (the order
     *                          goes where the customer accepted); on a quote sent before addresses, required
     * @param billingAddressId  the customer's BILLING address; absent: the default one, else the shipping address
     */
    record Conversion(long version, UUID shippingAddressId, UUID billingAddressId) {
    }

    /** Idempotent on {@code requestId}: a retry returns the quote the first call created. */
    QuoteView create(CurrentUser user, Create command);

    PageResponse<Row> list(CurrentUser user, Criteria criteria);

    /**
     * {@link #list}'s quotes under the same criteria and the same visibility, counted per status in one grouped
     * statement instead of listed; the criteria's page, size and sort are ignored.
     */
    StatusCounts statusCounts(CurrentUser user, Criteria criteria);

    QuoteView get(CurrentUser user, UUID quoteId);

    /**
     * @param projectId binds a project to a legacy draft (flow audit 2026-12-03 §2.3); null keeps the quote's project,
     *                  another project than the quote's is QUOTE_PROJECT_FIXED
     */
    QuoteView edit(CurrentUser user, UUID quoteId, long version, UUID projectId, Draft draft);

    /**
     * {@link #edit(CurrentUser, UUID, long, UUID, Draft)} keeping the quote's project. Not a default method: one would
     * run outside the implementation's transaction and call its other overload past the proxy.
     */
    QuoteView edit(CurrentUser user, UUID quoteId, long version, Draft draft);

    /**
     * DRAFT → SENT, or - when a price break is more than the threshold below its reference, or has none (14 BR-10) - held
     * as a DRAFT for the Sales Manager to approve: {@link QuoteView#priceReviewPending} says which.
     */
    QuoteView send(CurrentUser user, UUID quoteId, long version);


    /**
     * B2.3: the prices approved and the quote sent; {@code noteToSales}: Sales read the note. For this quote alone
     * (owner decision D2, 16/12: no price becomes a SKU's band from a review).
     */
    QuoteView approvePrice(CurrentUser user, UUID quoteId, long version, String note, boolean noteToSales);

    /** B2.3: the quote's latest price review with every break's cost and margin, for the Sales Manager. */
    PriceReviewMargins priceReviewMargins(CurrentUser user, UUID quoteId);

    /** 14 BR-10: the Sales Manager rejects them, saying why; the draft goes back to Sales. */
    QuoteView rejectPrice(CurrentUser user, UUID quoteId, long version, String reason);

    /** 14 BR-10: Sales takes a quote held for approval back, to change it. */
    QuoteView withdrawPriceReview(CurrentUser user, UUID quoteId, long version);

    QuoteView accept(CurrentUser user, UUID quoteId, Acceptance acceptance);

    QuoteView requestChanges(CurrentUser user, UUID quoteId, long version, String feedback);

    /** CHANGES_REQUESTED → DRAFT, the next revision, for Sales to edit and send again. */
    QuoteView reopen(CurrentUser user, UUID quoteId, long version);

    /** SENT → DRAFT: Sales take a sent quote back to revise it, saying why to the customer (flow audit §5). */
    QuoteView withdraw(CurrentUser user, UUID quoteId, long version, String reason);

    QuoteView cancel(CurrentUser user, UUID quoteId, long version, String reason);

    /**
     * ACCEPTED → CONVERTED with exactly one sales order, at the accepted quantities and prices, delivered to the address
     * the customer accepted on the quote (VC-8). Calling it again for a converted quote returns the same order; a failed
     * placement (stock, credit terms) leaves the quote ACCEPTED and creates nothing.
     */
    QuoteView convert(CurrentUser user, UUID quoteId, Conversion conversion);

    /** Writes EXPIRED on sent quotes past their validity, at most {@code limit}; returns how many. */
    int expireDue(int limit);
}
