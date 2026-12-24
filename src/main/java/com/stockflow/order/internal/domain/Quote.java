package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * A B2B quote (SCRUM-448, 03-state-machines §18): what Sales offers a known customer — lines of cartons of the
 * customer's own SKUs with price breaks (kltn-docs 14 BR-04, BR-07, BR-08; 4B-2), a payment term, a validity — and
 * the customer's answer.
 *
 * <p>Rules carried over from PR #38's {@code DesignQuote}: the company issues (sends) and the customer
 * assents, separately; accepted terms are never revised; only a draft is edited. New here: several
 * lines, price tiers with a minimum order quantity, the payment term, EXPIRED, and conversion to exactly
 * one order.</p>
 *
 * <p>A quote drafted before 4B-2 on blanks and designs ({@link QuoteLine#legacy()}) is kept as it was, to read
 * (QD-16): it is not sent, accepted or converted ({@code QUOTE_LINES_LEGACY}). A draft of one is revised onto the
 * customer's own SKUs, which replaces every line; anything else about it ends as its status allows (cancelled,
 * expired).</p>
 *
 * <p>A draft with a price below its floor waits for the Sales Manager (kltn-docs 14 BR-10 as changed on 2026-11-26;
 * B2.3): {@link #submitForPriceReview} keeps it a DRAFT - so the customer, who never sees a draft, sees nothing of
 * it - and locks it; {@link #approvePrice} sends it, {@link #rejectPrice} and {@link #withdrawPriceReview} hand it back
 * to Sales. Which prices need it is the service's to measure ({@code QuoteFloorCheck}); the quote holds the state and
 * the bands each break was sent with ({@link #takeBands}).</p>
 *
 * <p>Every method checks before it changes anything, so a refused call leaves the quote as it was. The
 * CHECK constraints of {@code ordering.quote} mirror each invariant here.</p>
 */
public final class Quote {

    public static final int MAX_TEXT = 2000;
    public static final int MAX_CANCELLATION_REASON = 500;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    /** How a validity is written in a message people read: the business day and time, in Vietnam. */
    public static final java.time.format.DateTimeFormatter VALID_UNTIL = java.time.format.DateTimeFormatter
            .ofPattern("dd/MM/yyyy HH:mm").withZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));

    /**
     * The commercial content Sales edits while the quote is a draft. No payment term or deposit share since 4B-10: how
     * the customer pays is the sales contract's installment plan (15 BR-01).
     *
     * @param requestedDeliveryDate the date the customer asks to receive the goods (SCRUM-502, PROD-DUE): copied onto
     *                              every print line of the order the quote becomes. Null when the customer asked for
     *                              none.
     * @param plannedDeliveryBatches in how many deliveries the goods are expected to go (HOP-DONG-API-2 QF, QUYET-DINH
     *                              C1): the delivery plan the shipping fee was priced for, 1 to
     *                              {@link ContractTerms#MAX_ROWS} - a contract has no more batches than that. Each
     *                              carton line spreads its cartons over them ({@link QuoteLine#batchCartons()}, VC-10)
     *                              and each batch's vehicles are priced on their own; the contract's schedule is still
     *                              agreed on its own and only warned about when it differs (O-14). Null on an offer
     *                              written before; a draft saved since has one (1 when Sales gave none)
     * @param deliveryProvinceCode  the province the goods are expected to go to (QF), as an address names it - code and
     *                              name together, both or neither. With a delivery address, the address's own (VC-7);
     *                              without one, a draft may still be priced by province alone
     * @param deliveryProvinceName  its name, as the province list Sales chose it from names it
     * @param deliveryAddress       VC-7, VC-8: the address the goods go to, a snapshot of the customer's book entry -
     *                              what the customer accepts and the order is delivered to. Required to send; null on
     *                              an offer written before, and on a draft without one yet
     * @param originWarehouseId     VC-9: the warehouse Sales expect the goods to leave from - the route the shipping is
     *                              priced on, and since the owner's decision of 2026-12-06 the warehouse the order ships
     *                              from: chosen for it when it is confirmed, unless Sales change it then (the fee stays
     *                              priced from here). Required to send
     */
    public record Offer(Instant validUntil, String terms, java.time.LocalDate requestedDeliveryDate,
                        List<QuoteLine> lines, List<QuoteFee> fees, Integer plannedDeliveryBatches,
                        String deliveryProvinceCode, String deliveryProvinceName, QuoteDeliveryAddress deliveryAddress,
                        UUID originWarehouseId) {

        public static final int MAX_PROVINCE_CODE = 20;
        public static final int MAX_PROVINCE_NAME = 120;

        /** An offer without a delivery address or an origin warehouse (written before VC-7, VC-9). */
        public Offer(Instant validUntil, String terms, java.time.LocalDate requestedDeliveryDate,
                     List<QuoteLine> lines, List<QuoteFee> fees, Integer plannedDeliveryBatches,
                     String deliveryProvinceCode, String deliveryProvinceName) {
            this(validUntil, terms, requestedDeliveryDate, lines, fees, plannedDeliveryBatches, deliveryProvinceCode,
                    deliveryProvinceName, null, null);
        }

        /** An offer without a delivery plan (QF). */
        public Offer(Instant validUntil, String terms, java.time.LocalDate requestedDeliveryDate,
                     List<QuoteLine> lines, List<QuoteFee> fees) {
            this(validUntil, terms, requestedDeliveryDate, lines, fees, null, null, null);
        }

        /** An offer without fee lines. */
        public Offer(Instant validUntil, String terms, java.time.LocalDate requestedDeliveryDate,
                     List<QuoteLine> lines) {
            this(validUntil, terms, requestedDeliveryDate, lines, List.of());
        }

        /** The same offer with {@code fees} instead of its own (B2.5: the plate charges taken or cleared). */
        public Offer withFees(List<QuoteFee> fees) {
            return new Offer(validUntil, terms, requestedDeliveryDate, lines, fees, plannedDeliveryBatches,
                    deliveryProvinceCode, deliveryProvinceName, deliveryAddress, originWarehouseId);
        }

        /** An offer without a requested delivery date. */
        public Offer(Instant validUntil, String terms, List<QuoteLine> lines) {
            this(validUntil, terms, null, lines, List.of());
        }

        public Offer {
            Objects.requireNonNull(validUntil, "validUntil");
            terms = terms == null || terms.isBlank() ? null : terms.strip();
            if (terms != null && terms.length() > MAX_TEXT) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Terms are at most " + MAX_TEXT + " characters")
                        .localized("refusal.quote.termsTooLong", MAX_TEXT);
            }
            if (lines == null || lines.isEmpty()) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A quote needs at least one line")
                        .localized("refusal.quote.noLine");
            }
            if (plannedDeliveryBatches != null
                    && (plannedDeliveryBatches < 1 || plannedDeliveryBatches > ContractTerms.MAX_ROWS)) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The planned deliveries are 1 to "
                        + ContractTerms.MAX_ROWS + ", not " + plannedDeliveryBatches,
                        List.of(com.stockflow.common.api.FieldError.of("plannedDeliveryBatches",
                                "1 to " + ContractTerms.MAX_ROWS)));
            }
            deliveryProvinceCode = deliveryProvinceCode == null || deliveryProvinceCode.isBlank() ? null
                    : deliveryProvinceCode.strip();
            deliveryProvinceName = deliveryProvinceName == null || deliveryProvinceName.isBlank() ? null
                    : deliveryProvinceName.strip();
            if ((deliveryProvinceCode == null) != (deliveryProvinceName == null)
                    || deliveryProvinceCode != null && (deliveryProvinceCode.length() > MAX_PROVINCE_CODE
                    || deliveryProvinceName.length() > MAX_PROVINCE_NAME)) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The delivery province is a code of at most "
                        + MAX_PROVINCE_CODE + " characters with its name of at most " + MAX_PROVINCE_NAME
                        + ", both or neither", List.of(com.stockflow.common.api.FieldError.of("deliveryProvinceName",
                                "code and name, both or neither")));
            }
            var numbers = new HashSet<Integer>();
            var quoted = new HashSet<String>();
            boolean legacy = lines.getFirst().legacy();
            for (QuoteLine line : lines) {
                if (!numbers.add(line.lineNo())) {
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Line " + line.lineNo() + " appears twice")
                            .localized("refusal.quote.lineTwice", line.lineNo());
                }
                if (line.legacy() != legacy) {
                    throw new IllegalArgumentException("A quote's lines are all cartons of the customer's SKUs, or all "
                            + "lines drafted before them");
                }
                // A SKU once per quote (14 BR-22); on a legacy quote, one design once per blank.
                String key = line.legacy() ? line.sku().code() + "|" + line.designSnapshotId() : line.sku().code();
                if (!quoted.add(key)) {
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED, line.legacy()
                            ? "The same design on blank " + line.sku().code() + " is quoted twice"
                            : "SKU " + line.sku().code() + " is quoted twice; one line per SKU")
                            .localized(line.legacy() ? "refusal.quote.legacyDesignTwice" : "refusal.quote.skuTwice",
                                    line.sku().code());
                }
            }
            lines = List.copyOf(lines);
            fees = fees == null ? List.of() : List.copyOf(fees);
            // VC-7: with an address, the province is the address's own - one place the route is read from.
            if (deliveryAddress != null && !deliveryAddress.provinceCode().equals(deliveryProvinceCode)) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The delivery province is the delivery "
                        + "address's, " + deliveryAddress.provinceCode() + ", not " + deliveryProvinceCode,
                        List.of(com.stockflow.common.api.FieldError.localized("deliveryProvinceCode",
                                "the province of the delivery address", null, "refusal.quote.deliveryProvinceOfAddress",
                                deliveryAddress.provinceCode())))
                        .localized("refusal.quote.deliveryProvinceOfAddress", deliveryAddress.provinceCode());
            }
            requireBatches(lines, plannedDeliveryBatches);
            // 4B-3 (14 BR-17, BR-20): at most one shipping fee; one plate fee per SKU on the quote, none on a legacy one.
            var platedSkus = new HashSet<String>();
            var onQuote = new HashSet<String>();
            lines.forEach(line -> onQuote.add(line.sku().code()));
            int shipping = 0;
            for (QuoteFee fee : fees) {
                if (legacy) {
                    throw new IllegalArgumentException("A quote drafted on blanks and designs has no fee lines");
                }
                if (fee.kind() == com.stockflow.order.api.FeeKind.SHIPPING_FEE) {
                    if (++shipping > 1) {
                        throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A quote has one shipping fee at most")
                                .localized("refusal.quote.oneShippingFee");
                    }
                } else if (fee.kind() == com.stockflow.order.api.FeeKind.CARTON_SURCHARGE) {
                    continue; // requireDerivedCartonSurcharges, below
                } else if (!onQuote.contains(fee.sku().code())) {
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                            "A plate fee is for a SKU on the quote, not " + fee.sku().code())
                            .localized("refusal.quote.plateFeeNotOnQuote", fee.sku().code());
                } else if (!platedSkus.add(fee.sku().code())) {
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                            "SKU " + fee.sku().code() + " has one plate fee at most")
                            .localized("refusal.quote.onePlateFee", fee.sku().code());
                }
            }
            requireDerivedShippingFee(lines, fees);
            requireDerivedCartonSurcharges(lines, fees);
        }

        /**
         * Pricing plan 2026-12-03 section 4: the CARTON_SURCHARGE fee lines are the lines' surcharges per carton - one
         * per surcharged SKU, surcharge x cartons, at the line's tax class and rate (a surcharge is part of the goods'
         * taxable price, Luat 48/2024/QH15 art. 7.2) - and never a figure typed beside them.
         * {@code check_quote_carton_surcharges} says it again at the commit.
         */
        private static void requireDerivedCartonSurcharges(List<QuoteLine> lines, List<QuoteFee> fees) {
            Map<String, QuoteLine> surcharged = new java.util.HashMap<>();
            for (QuoteLine line : lines) {
                if (line.cartonSurcharge() != null) {
                    surcharged.put(line.sku().code(), line);
                }
            }
            var charged = new HashSet<String>();
            for (QuoteFee fee : fees) {
                if (fee.kind() != com.stockflow.order.api.FeeKind.CARTON_SURCHARGE) {
                    continue;
                }
                QuoteLine line = surcharged.get(fee.sku().code());
                boolean agrees = line != null && charged.add(fee.sku().code())
                        && fee.amount().amount().compareTo(line.cartonSurchargeAmount()) == 0
                        && java.util.Objects.equals(fee.taxClass(), line.taxClass())
                        && (fee.taxRate() == null ? line.taxRate() == null
                                : line.taxRate() != null && fee.taxRate().compareTo(line.taxRate()) == 0);
                if (!agrees) {
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A carton surcharge is its line's "
                            + "surcharge per carton x cartons, at the line's VAT; it is not typed")
                            .localized("refusal.quote.cartonSurchargeDerived", fee.sku().code());
                }
            }
            if (!charged.equals(surcharged.keySet())) {
                throw new IllegalArgumentException("Every surcharged line has its CARTON_SURCHARGE fee line");
            }
        }

        /** Pricing plan section 4: the CARTON_SURCHARGE fee lines the lines' surcharges make, one per surcharged SKU. */
        public static List<QuoteFee> derivedCartonSurcharges(List<QuoteLine> lines) {
            List<QuoteFee> derived = new java.util.ArrayList<>();
            for (QuoteLine line : lines) {
                if (line.cartonSurcharge() != null) {
                    derived.add(new QuoteFee(com.stockflow.common.id.Identifiers.newId(), com.stockflow.order.api.FeeKind.CARTON_SURCHARGE,
                            line.sku(), new com.stockflow.common.domain.Money(line.cartonSurchargeAmount(),
                            com.stockflow.common.domain.Money.VND), line.taxClass(), line.taxRate()));
                }
            }
            return derived;
        }

        /**
         * VC-10, HOP-DONG-API §1.2 rules 1 and 3 (rule 2 is each line's own): once a line carries its cartons per
         * batch, every carton line has one figure per planned batch, and no batch is empty over the quote. An offer
         * written before has no split at all, and is read as it was.
         */
        private static void requireBatches(List<QuoteLine> lines, Integer batches) {
            if (lines.stream().allMatch(line -> line.batchCartons() == null)) {
                return;
            }
            List<DeliveryBatchSplit.LineSplit> splits = new java.util.ArrayList<>();
            for (int i = 0; i < lines.size(); i++) {
                QuoteLine line = lines.get(i);
                if (!line.legacy()) {
                    splits.add(new DeliveryBatchSplit.LineSplit(i, line.lineNo(), line.quantity(), line.batchCartons()));
                }
            }
            DeliveryBatchSplit.require(splits, batches == null ? 0 : batches);
        }

        /**
         * VC-1, VC-2: once a line carries its surcharge per carton, the shipping fee line is theirs - the sum of
         * surcharge x cartons, there when above 0 and absent at 0 (14 BR-20) - and never a figure typed beside them. An
         * offer whose lines carry none (written by the old form) keeps the fee Sales typed until it is sent (O-13).
         */
        private static void requireDerivedShippingFee(List<QuoteLine> lines, List<QuoteFee> fees) {
            if (lines.stream().allMatch(line -> line.shippingSurchargePerCarton() == null)) {
                return;
            }
            BigDecimal derived = FreightBudgetMath.fee(lines.stream().map(line -> new FreightBudgetMath.Surcharge(
                    line.quantity(), line.shippingSurchargePerCarton())).toList());
            QuoteFee shipping = fees.stream().filter(fee -> fee.kind() == com.stockflow.order.api.FeeKind.SHIPPING_FEE)
                    .findFirst().orElse(null);
            boolean agrees = shipping == null ? derived.signum() == 0
                    : derived.signum() > 0 && shipping.amount() != null
                    && shipping.amount().amount().compareTo(derived) == 0;
            if (!agrees) {
                throw new BusinessException(ErrorCode.QUOTE_SHIPPING_FEE_DERIVED, "The shipping fee is the sum of the "
                        + "lines' surcharges per carton, " + derived.toPlainString() + " VND")
                        .localized("refusal.quote.shippingFeeDerived", derived.toPlainString());
            }
        }

        /** VC-1: the SHIPPING_FEE amount the lines' surcharges make; null while no line carries one. */
        public BigDecimal derivedShippingFee() {
            if (lines.stream().allMatch(line -> line.shippingSurchargePerCarton() == null)) {
                return null;
            }
            return FreightBudgetMath.fee(lines.stream().map(line -> new FreightBudgetMath.Surcharge(line.quantity(),
                    line.shippingSurchargePerCarton())).toList());
        }

        /** Whether every carton line carries its surcharge: the fee line is then the lines' (VC-1). */
        public boolean shippingFeeDerived() {
            return !legacy() && lines.stream().allMatch(line -> line.shippingSurchargePerCarton() != null);
        }

        /**
         * 14 BR-07: the quantity of each priced SKU reaches its MOQ. A rule for writing an offer - drafting, revising,
         * sending - and not for building one: an offer read back from the rows or from the quote's history is what was
         * quoted, and a tier changed since (the WF-05 demo seed holds 5-carton lines under a 20-carton break) must not
         * keep it from opening (owner decision, WF-02 r6 question 1).
         */
        void requireMoq() {
            Map<String, Integer> bySku = quantityBySku(lines, QuoteLine::quantity);
            for (QuoteLine line : lines) {
                int quantity = bySku.get(line.sku().code());
                if (line.priced() && quantity < line.moq()) {
                    throw QuoteLine.belowMoq(line.lineNo(), line.sku().code(), quantity, line.moq(),
                            "Line %d: %d %s of %s on this quote, below its MOQ of %d".formatted(line.lineNo(), quantity,
                                    line.noun(), line.sku().code(), line.moq()));
                }
            }
        }

        /** Whether the lines were drafted before 4B-2, on blanks and designs: the quote is kept to read (QD-16). */
        public boolean legacy() {
            return lines.getFirst().legacy();
        }

        /** Whether every line has its price: what a quote needs before it is sent (R1). */
        public boolean priced() {
            return lines.stream().allMatch(QuoteLine::priced);
        }

        /**
         * The proposed quantity of this SKU over every line (cartons; units of a blank on a legacy quote, every design
         * on it together - P5): what picks each line's price break (14 BR-07).
         */
        public int proposedQuantity(String sku) {
            return quantityBySku(lines, QuoteLine::quantity).getOrDefault(sku, 0);
        }
    }

    /** The quantity per SKU (per blank on a legacy quote, every design on it together); never across SKUs. */
    private static Map<String, Integer> quantityBySku(List<QuoteLine> lines,
                                                      java.util.function.ToIntFunction<QuoteLine> quantity) {
        Map<String, Integer> total = new HashMap<>();
        for (QuoteLine line : lines) {
            total.merge(line.sku().code(), quantity.applyAsInt(line), Math::addExact);
        }
        return total;
    }

    private final UUID id;
    private final String quoteNumber;
    private final UUID requestId;
    private final UUID customerId;
    private QuoteStatus status;
    private int revision;
    private Offer offer;
    private Instant sentAt;
    private UUID sentBy;
    private Instant respondedAt;
    private UUID respondedBy;
    private String customerFeedback;
    private String cancellationReason;
    private UUID convertedOrderId;
    private Instant convertedAt;
    /** 14 BR-10: a draft waiting for the Sales Manager to approve its prices (ck_quote_price_review: only a DRAFT). */
    private boolean priceReviewPending;
    /**
     * 14 BR-26: the customer's Sales owner when the quote was drawn up - what sales per salesperson are counted by. Set
     * once, at drafting, and never changed (tg_quote_sales_owner_fixed): moving the customer to another salesperson
     * leaves it as it was. Null when the customer had no owner. Not who is told anything: that is the owner of today.
     */
    private UUID salesOwnerId;
    /**
     * Flow audit 2026-12-03 §2: the design project the quote is drawn up for - every line names a SKU of a design in it
     * now (tg_quote_line_in_project; the service checks first, QUOTE_LINE_OUTSIDE_PROJECT). Null only on a legacy quote,
     * drawn up before quotes had a project, until Sales binds one to it while it is a draft ({@link #bindProject}).
     */
    private UUID projectId;
    /** Drawn up before quotes had a project and none was found for it: a trace that never changes (tg_quote_project). */
    private boolean legacyNoProject;
    /**
     * Why a quote the customer has seen is a draft again (ck_quote_revision_cause: set exactly while revising): the
     * customer asked for changes, or Sales took it back. Null otherwise.
     */
    private RevisionCause revisionCause;
    /** The reason Sales gave, which the customer reads, when Sales took the quote back; null otherwise. */
    private String revisionNote;

    /** Why a quote that was sent is a draft again. */
    public enum RevisionCause { CUSTOMER_CHANGES, SALES_WITHDRAWN }

    /** Flow audit 2026-12-03 §6: a quote, or a supplementary quote amending the order a quote became. */
    public enum Kind { STANDARD, SUPPLEMENT }

    /**
     * What makes a quote a supplementary one (§6): the converted quote it continues, the order it amends, and n of its
     * number's {@code -BSn}. {@code ck_quote_supplement_shape} and {@code tg_quote_supplement} say it again.
     */
    public record Supplement(UUID baseQuoteId, UUID amendsOrderId, int number) {

        public Supplement {
            Objects.requireNonNull(baseQuoteId, "baseQuoteId");
            Objects.requireNonNull(amendsOrderId, "amendsOrderId");
            if (number < 1 || number > 99) {
                throw new IllegalArgumentException("A supplement is numbered 1 to 99 per quote");
            }
        }

        /** The number a supplement of {@code baseQuoteNumber} carries: {@code QT-...-BSn}. */
        public static String numberOf(String baseQuoteNumber, int number) {
            return baseQuoteNumber + "-BS" + number;
        }
    }

    /** §6: null on a standard quote. */
    private Supplement supplement;
    /** §6: the order lines a supplement removes; empty on a standard quote. */
    private List<QuoteLineRemoval> removals = List.of();
    /** Quote rework 18/12 (D9, D12): the costed pricing request the quote was drawn from; null on a quote of before. */
    private UUID pricingRequestId;

    private Quote(UUID id, String quoteNumber, UUID requestId, UUID customerId, QuoteStatus status, int revision,
                  Offer offer) {
        this.id = Objects.requireNonNull(id, "id");
        if (quoteNumber == null || quoteNumber.isBlank()) {
            throw new IllegalArgumentException("A quote needs a number");
        }
        this.quoteNumber = quoteNumber;
        this.requestId = Objects.requireNonNull(requestId, "requestId");
        this.customerId = Objects.requireNonNull(customerId, "customerId");
        this.status = Objects.requireNonNull(status, "status");
        if (revision < 1) {
            throw new IllegalArgumentException("Revisions start at 1");
        }
        this.revision = revision;
        this.offer = Objects.requireNonNull(offer, "offer");
    }

    public static Quote draft(UUID id, String quoteNumber, UUID requestId, UUID customerId, UUID projectId,
                              Offer offer) {
        return draft(id, quoteNumber, requestId, customerId, projectId, offer, null);
    }

    /**
     * A new draft of one design project (flow audit 2026-12-03 §2: a new quote always has one), with the customer's
     * Sales owner of this moment (14 BR-26); null when it has none.
     */
    public static Quote draft(UUID id, String quoteNumber, UUID requestId, UUID customerId, UUID projectId,
                              Offer offer, UUID salesOwnerId) {
        Objects.requireNonNull(projectId, "projectId");
        offer.requireMoq();
        Quote quote = new Quote(id, quoteNumber, requestId, customerId, QuoteStatus.DRAFT, 1, offer);
        quote.salesOwnerId = salesOwnerId;
        quote.projectId = projectId;
        return quote;
    }

    /**
     * A new supplementary quote (§6.3) of the converted quote {@code base}, for the order it became: of the base's
     * customer and project, its lines the whole order as it stands (every one KEEP) until Sales change it. Nothing in it
     * is the base's to change: the base stays CONVERTED, its conversion key and its order untouched.
     */
    public static Quote openSupplement(UUID id, Quote base, int number, UUID requestId, Offer offer,
                                       UUID salesOwnerId) {
        Objects.requireNonNull(base, "base");
        if (base.supplement != null || base.status != QuoteStatus.CONVERTED || base.projectId == null) {
            throw new IllegalArgumentException("A supplement continues a converted standard quote of a project");
        }
        requireRoles(offer);
        Quote quote = new Quote(id, Supplement.numberOf(base.quoteNumber, number), requestId, base.customerId,
                QuoteStatus.DRAFT, 1, offer);
        quote.supplement = new Supplement(base.id, base.convertedOrderId, number);
        quote.projectId = base.projectId;
        quote.salesOwnerId = salesOwnerId;
        return quote;
    }

    /**
     * Quote rework 18/12 (THIET-KE-BE §1.5, D9): the only way a new standard quote is drawn up - from a COSTED pricing
     * request, whose lines, cartons, batch split, delivery address and project it takes as they are; Sales only price
     * it. {@code quote_send_ready()} says the same again when it is sent.
     *
     * @throws BusinessException {@code PRICING_REQUEST_NOT_COSTED} unless the request is COSTED
     */
    public static Quote drawFrom(UUID id, String quoteNumber, UUID requestId, PricingRequest request, Offer offer,
                                 UUID salesOwnerId) {
        Objects.requireNonNull(request, "request");
        request.requireCosted();
        if (request.source() == PricingRequestSource.SUPPLEMENT) {
            throw new IllegalArgumentException("A supplement request opens a supplementary quote");
        }
        requireFromRequest(request, offer);
        Quote quote = draft(id, quoteNumber, requestId, request.customerId(), request.projectId(), offer, salesOwnerId);
        quote.pricingRequestId = request.id();
        return quote;
    }

    /**
     * The supplementary quote of {@link #openSupplement}, drawn from the COSTED SUPPLEMENT request of the base's order
     * (D16): its ADD/REPLACE lines are the request's, its KEEP lines the order's.
     *
     * @throws BusinessException {@code PRICING_REQUEST_NOT_COSTED}; {@code PRICING_REQUEST_SOURCE_INVALID} when the
     *                           request is not a supplement of the base's order
     */
    public static Quote openSupplement(UUID id, Quote base, int number, UUID requestId, PricingRequest request,
                                       Offer offer, UUID salesOwnerId) {
        Objects.requireNonNull(request, "request");
        if (request.source() != PricingRequestSource.SUPPLEMENT
                || !Objects.equals(request.amendsOrderId(), base.convertedOrderId)) {
            throw new BusinessException(ErrorCode.PRICING_REQUEST_SOURCE_INVALID, "Pricing request "
                    + request.requestNumber() + " is not a supplement of the order of quote " + base.quoteNumber);
        }
        request.requireCosted();
        requireFromRequest(request, offer);
        Quote quote = openSupplement(id, base, number, requestId, offer, salesOwnerId);
        quote.pricingRequestId = request.id();
        return quote;
    }

    /**
     * Moves a DRAFT onto a newer COSTED revision of its own pricing request (D12): CHANGES_REQUESTED and merge asks keep
     * the quote's number and thread while the request is corrected. The lines are the revision's; the service keeps a
     * line's price where its SKU stays. The bands go with the old lines.
     *
     * @throws BusinessException {@code QUOTE_PRICING_REQUEST_NOT_A_REVISION} unless {@code newer} is a newer revision
     *                           of the same root; {@code PRICING_REQUEST_NOT_COSTED}; {@code QUOTE_NOT_EDITABLE}
     */
    public void rebase(PricingRequest current, PricingRequest newer, Offer replacement) {
        Objects.requireNonNull(newer, "newer");
        requireStatus(QuoteStatus.DRAFT, "edit");
        requireNoPriceReview("edited");
        if (current == null || !current.id().equals(pricingRequestId) || !newer.rootId().equals(current.rootId())
                || newer.revisionNo() <= current.revisionNo()) {
            throw new BusinessException(ErrorCode.QUOTE_PRICING_REQUEST_NOT_A_REVISION, "Pricing request "
                    + newer.requestNumber() + " revision " + newer.revisionNo() + " is not a newer revision of the "
                    + "request quote " + quoteNumber + " was drawn from");
        }
        newer.requireCosted();
        requireFromRequest(newer, replacement);
        replacement.requireMoq();
        offer = replacement;
        pricingRequestId = newer.id();
    }

    /**
     * What a quote drawn from {@code request} must be (§1.5): one line per request line, in its order - its SKU,
     * cartons and batch split - each with exactly one price at its cartons, the request's batch count and address, no
     * origin warehouse, no shipping surcharge and no SHIPPING_FEE (the unit cost already carries the freight). A KEEP
     * line of a supplement is the order's and names no request line.
     */
    static void requireFromRequest(PricingRequest request, Offer offer) {
        Objects.requireNonNull(offer, "offer");
        // A supplement keeps its order's batches, address and freight as agreed (an order of before may carry a
        // surcharge and a shipping fee, D8): only its added and changed lines are the request's.
        boolean standard = request.source() != PricingRequestSource.SUPPLEMENT;
        List<QuoteLine> priced = offer.lines().stream()
                .filter(line -> line.amendment() == null || line.amendment().role() != QuoteLine.LineRole.KEEP)
                .toList();
        Map<UUID, PricingRequestLine> byId = new HashMap<>();
        request.lines().forEach(line -> byId.put(line.id(), line));
        var seen = new HashSet<UUID>();
        for (QuoteLine line : priced) {
            PricingRequestLine asked = line.pricingRequestLineId() == null ? null : byId.get(line.pricingRequestLineId());
            boolean same = asked != null && seen.add(asked.id()) && !line.legacy()
                    && asked.sku().equals(line.sku().code()) && asked.cartons() == line.quantity()
                    && (!standard || asked.batchCartons().equals(line.batchCartons())
                    && line.shippingSurchargePerCarton() == null)
                    && (line.tiers().isEmpty() || line.tiers().size() == 1
                    && line.tiers().getFirst().minQuantity() == line.quantity());
            if (!same) {
                throw lineNotFromRequest(line.pricingRequestLineId(), "Line " + line.lineNo() + " (" + line.sku().code()
                        + ") is not a line of pricing request " + request.requestNumber() + " as it was costed, at one "
                        + "price for its cartons");
            }
        }
        if (seen.size() != byId.size()) {
            UUID missing = byId.keySet().stream().filter(lineId -> !seen.contains(lineId)).findFirst().orElseThrow();
            throw lineNotFromRequest(missing, "Every line of pricing request " + request.requestNumber()
                    + " is on the quote");
        }
        if (standard && (!Objects.equals(offer.plannedDeliveryBatches(), request.batchCount())
                || offer.originWarehouseId() != null
                || offer.fees().stream().anyMatch(fee -> fee.kind() == com.stockflow.order.api.FeeKind.SHIPPING_FEE)
                || !sameAddress(offer.deliveryAddress(), request.address()))) {
            throw lineNotFromRequest(null, "The batches and delivery address are pricing request "
                    + request.requestNumber() + "'s, with no origin warehouse and no shipping fee");
        }
    }

    private static boolean sameAddress(QuoteDeliveryAddress quoted, PricingDeliveryAddress asked) {
        return quoted != null && asked != null && Objects.equals(quoted.addressId(), asked.addressId())
                && Objects.equals(quoted.line1(), asked.line1()) && Objects.equals(quoted.wardCode(), asked.wardCode())
                && Objects.equals(quoted.provinceCode(), asked.provinceCode())
                && Objects.equals(quoted.recipientName(), asked.recipientName())
                && Objects.equals(quoted.phone(), asked.phone());
    }

    /** A quote of before has no request: its lines are priced only by drawing it up again from one. */
    public static BusinessException lineNotFromRequestOf(String quoteNumber) {
        return lineNotFromRequest(null, "Quote " + quoteNumber + " was not drawn from a pricing request: draw it up "
                + "again from one");
    }

    public static BusinessException lineNotFromRequest(UUID lineId, String message) {
        Map<String, Object> details = new HashMap<>();
        if (lineId != null) {
            details.put("lineId", lineId.toString());
        }
        return new BusinessException(ErrorCode.QUOTE_LINE_FROM_PRICING_REQUEST, message, List.of(), details);
    }

    /** Rehydration of the pricing request the quote was drawn from; null on a quote of before. */
    public Quote restorePricingRequest(UUID requestId) {
        this.pricingRequestId = requestId;
        return this;
    }

    /** The costed pricing request the quote was drawn from (D9); null on a quote of before. */
    public UUID pricingRequestId() { return pricingRequestId; }

    private static void requireRoles(Offer offer) {
        if (offer.lines().stream().anyMatch(line -> line.amendment() == null)) {
            throw new IllegalArgumentException("Every line of a supplement says what it does to the order");
        }
    }

    /** Rehydration of what makes it a supplement, and the lines it removes. */
    public Quote restoreSupplement(Supplement what, List<QuoteLineRemoval> removed) {
        this.supplement = what;
        this.removals = List.copyOf(removed == null ? List.of() : removed);
        return this;
    }

    /** Rehydration from the rows: no transition is replayed. */
    public static Quote restore(UUID id, String quoteNumber, UUID requestId, UUID customerId, QuoteStatus status,
                                int revision, Offer offer, Instant sentAt, UUID sentBy, Instant respondedAt,
                                UUID respondedBy, String customerFeedback, String cancellationReason,
                                UUID convertedOrderId, Instant convertedAt) {
        return restore(id, quoteNumber, requestId, customerId, status, revision, offer, sentAt, sentBy, respondedAt,
                respondedBy, customerFeedback, cancellationReason, convertedOrderId, convertedAt, false);
    }

    /** Rehydration from the rows, with whether the draft waits for its prices to be approved (14 BR-10). */
    public static Quote restore(UUID id, String quoteNumber, UUID requestId, UUID customerId, QuoteStatus status,
                                int revision, Offer offer, Instant sentAt, UUID sentBy, Instant respondedAt,
                                UUID respondedBy, String customerFeedback, String cancellationReason,
                                UUID convertedOrderId, Instant convertedAt, boolean priceReviewPending) {
        return restore(id, quoteNumber, requestId, customerId, status, revision, offer, sentAt, sentBy, respondedAt,
                respondedBy, customerFeedback, cancellationReason, convertedOrderId, convertedAt, priceReviewPending,
                null);
    }

    /** Rehydration from the rows, with the Sales owner recorded when it was drawn up (14 BR-26). */
    public static Quote restore(UUID id, String quoteNumber, UUID requestId, UUID customerId, QuoteStatus status,
                                int revision, Offer offer, Instant sentAt, UUID sentBy, Instant respondedAt,
                                UUID respondedBy, String customerFeedback, String cancellationReason,
                                UUID convertedOrderId, Instant convertedAt, boolean priceReviewPending,
                                UUID salesOwnerId) {
        return restore(id, quoteNumber, requestId, customerId, status, revision, offer, sentAt, sentBy, respondedAt,
                respondedBy, customerFeedback, cancellationReason, convertedOrderId, convertedAt, priceReviewPending,
                salesOwnerId, null, true, sentAt != null && status == QuoteStatus.DRAFT
                        ? RevisionCause.CUSTOMER_CHANGES : null, null);
    }

    /** Rehydration from the rows, with the project, the legacy mark and why a sent quote is a draft again. */
    public static Quote restore(UUID id, String quoteNumber, UUID requestId, UUID customerId, QuoteStatus status,
                                int revision, Offer offer, Instant sentAt, UUID sentBy, Instant respondedAt,
                                UUID respondedBy, String customerFeedback, String cancellationReason,
                                UUID convertedOrderId, Instant convertedAt, boolean priceReviewPending,
                                UUID salesOwnerId, UUID projectId, boolean legacyNoProject,
                                RevisionCause revisionCause, String revisionNote) {
        if (priceReviewPending && status != QuoteStatus.DRAFT) {
            throw new IllegalArgumentException("Only a draft waits for its prices to be approved");
        }
        if (projectId == null && !legacyNoProject) {
            throw new IllegalArgumentException("Only a legacy quote has no project");
        }
        Quote quote = new Quote(id, quoteNumber, requestId, customerId, status, revision, offer);
        quote.projectId = projectId;
        quote.legacyNoProject = legacyNoProject;
        quote.revisionCause = revisionCause;
        quote.revisionNote = revisionNote;
        quote.priceReviewPending = priceReviewPending;
        quote.sentAt = sentAt;
        quote.sentBy = sentBy;
        quote.respondedAt = respondedAt;
        quote.respondedBy = respondedBy;
        quote.customerFeedback = customerFeedback;
        quote.cancellationReason = cancellationReason;
        quote.convertedOrderId = convertedOrderId;
        quote.convertedAt = convertedAt;
        quote.salesOwnerId = salesOwnerId;
        return quote;
    }

    /** The status as the customer and Sales see it: a sent quote past its validity is EXPIRED. */
    public QuoteStatus statusAt(Instant now) {
        return status == QuoteStatus.SENT && !now.isBefore(offer.validUntil()) ? QuoteStatus.EXPIRED : status;
    }

    /**
     * A legacy draft (no project) is bound to a project by Sales (flow audit 2026-12-03 §2.3). Only once and only on a
     * draft: a quote never moves from one project to another (tg_quote_project). The service checks the project is the
     * customer's and its lines are in it.
     */
    public void bindProject(UUID project) {
        Objects.requireNonNull(project, "project");
        if (project.equals(projectId)) {
            return;
        }
        if (projectId != null) {
            throw new BusinessException(ErrorCode.QUOTE_PROJECT_FIXED,
                    "Quote %s belongs to project %s; its project cannot change".formatted(quoteNumber, projectId))
                    .localized("refusal.quote.projectFixed", quoteNumber);
        }
        requireStatus(QuoteStatus.DRAFT, "edit");
        requireNoPriceReview("edited");
        projectId = project;
    }

    /** Only a draft changes; a quote already sent is revised by the customer asking for changes. */
    public void revise(Offer replacement) {
        Objects.requireNonNull(replacement, "replacement");
        requireStatus(QuoteStatus.DRAFT, "edit");
        requireNoPriceReview("edited");
        replacement.requireMoq();
        if (pricingRequestId != null) {
            requireSameRequestLines(replacement);
        }
        offer = replacement;
    }

    /**
     * §1.5: a quote drawn from a request changes its prices, never what the request froze - each line the same request
     * line, SKU, cartons and split as now, the same batches and address, still no freight.
     */
    private void requireSameRequestLines(Offer replacement) {
        Map<UUID, QuoteLine> now = new HashMap<>();
        offer.lines().stream().filter(line -> line.pricingRequestLineId() != null)
                .forEach(line -> now.put(line.pricingRequestLineId(), line));
        var seen = new HashSet<UUID>();
        for (QuoteLine line : replacement.lines()) {
            if (line.amendment() != null && line.amendment().role() == QuoteLine.LineRole.KEEP) {
                continue;
            }
            QuoteLine before = line.pricingRequestLineId() == null ? null : now.get(line.pricingRequestLineId());
            boolean same = before != null && seen.add(line.pricingRequestLineId())
                    && before.sku().equals(line.sku()) && before.quantity() == line.quantity()
                    && Objects.equals(before.batchCartons(), line.batchCartons())
                    && (supplement != null || line.shippingSurchargePerCarton() == null)
                    && (line.tiers().isEmpty() || line.tiers().size() == 1
                    && line.tiers().getFirst().minQuantity() == line.quantity());
            if (!same) {
                throw lineNotFromRequest(line.pricingRequestLineId(), "Line " + line.lineNo() + " of quote "
                        + quoteNumber + " is its pricing request's: only its price changes");
            }
        }
        if (seen.size() != now.size()) {
            throw lineNotFromRequest(now.keySet().stream().filter(id -> !seen.contains(id)).findFirst().orElse(null),
                    "Every line of quote " + quoteNumber + "'s pricing request stays on it");
        }
        if (supplement == null && (!Objects.equals(replacement.plannedDeliveryBatches(), offer.plannedDeliveryBatches())
                || !Objects.equals(replacement.deliveryAddress(), offer.deliveryAddress())
                || replacement.originWarehouseId() != null)
                || supplement == null && replacement.fees().stream()
                .anyMatch(f -> f.kind() == com.stockflow.order.api.FeeKind.SHIPPING_FEE)) {
            throw lineNotFromRequest(null, "The batches and delivery address of quote " + quoteNumber
                    + " are its pricing request's, with no freight");
        }
    }

    /**
     * A supplement's draft revised (§6.3): the whole order after the change, every line saying what it does to it, and
     * the order lines it removes - replaced together, as {@link #revise} replaces an offer.
     */
    public void reviseSupplement(Offer replacement, List<QuoteLineRemoval> removed) {
        requireSupplement();
        requireRoles(replacement);
        revise(replacement);
        this.removals = List.copyOf(removed);
    }

    private void requireSupplement() {
        if (supplement == null) {
            throw new IllegalStateException("Quote " + quoteNumber + " is not a supplementary quote");
        }
    }

    /** DRAFT → SENT. The validity must still lie ahead: a quote is never sent already expired. */
    public void send(UUID by, Instant now) {
        Objects.requireNonNull(by, "by");
        requireStatus(QuoteStatus.DRAFT, "send");
        requireNoPriceReview("sent");
        requireSendable(now);
        status = QuoteStatus.SENT;
        sentAt = now;
        sentBy = by;
        clearRevisionCause();
    }

    /**
     * 14 BR-10: the draft, ready to be sent, waits for the Sales Manager instead - it stays a DRAFT, locked against
     * edits until approved, rejected or withdrawn. Checked as {@link #send} is, so a quote that could not be sent is not
     * put in front of the Sales Manager either.
     */
    public void submitForPriceReview(UUID by, Instant now) {
        Objects.requireNonNull(by, "by");
        requireStatus(QuoteStatus.DRAFT, "send");
        requireNoPriceReview("sent");
        requireSendable(now);
        priceReviewPending = true;
    }

    /**
     * 14 BR-10: the Sales Manager approved the prices; the quote is sent at once, as {@code sentBy} - the Sales account
     * that asked, who follows it with the customer. Checked again as {@link #send}: the validity may have passed while it
     * waited, and a refusal leaves it waiting.
     */
    public void approvePrice(UUID sentBy, Instant now) {
        Objects.requireNonNull(sentBy, "sentBy");
        requirePriceReview();
        requireSendable(now);
        priceReviewPending = false;
        status = QuoteStatus.SENT;
        sentAt = now;
        this.sentBy = sentBy;
        clearRevisionCause();
    }

    /** 14 BR-10: the Sales Manager rejected the prices; the draft is Sales' to edit again, its bands cleared. */
    public void rejectPrice() {
        requirePriceReview();
        priceReviewPending = false;
        clearBands();
    }

    /** 14 BR-10: Sales takes the draft back from the Sales Manager to change it, its bands cleared. */
    public void withdrawPriceReview() {
        requirePriceReview();
        priceReviewPending = false;
        clearBands();
    }

    /**
     * B2.3: the band each break is sent with (THIET-KE c.9), by line id then by the break's first carton - taken while
     * the quote is still a DRAFT not waiting for review, and stored before its status moves
     * ({@code tg_quote_send_ready} reads them at that move; the breaks are frozen after it). A line not named takes
     * none: a KEEP line of a supplement, which is not measured.
     */
    public void takeBands(Map<UUID, Map<Integer, BandSnapshot>> byLine) {
        Objects.requireNonNull(byLine, "byLine");
        requireStatus(QuoteStatus.DRAFT, "send");
        requireNoPriceReview("sent");
        for (QuoteLine line : offer.lines()) {
            line.takeBands(byLine.getOrDefault(line.id(), Map.of()));
        }
    }

    /**
     * B2.5 (THIET-KE c.13): the plate set each plate fee is charged for, by fee id, taken with the bands - while the
     * quote is a DRAFT not waiting for review, stored before its status moves ({@code tg_quote_send_ready} reads them).
     * A fee not named takes none: one a supplement carries from its order, or one of a SKU no plate set makes yet.
     */
    public void takePlateCharges(Map<UUID, QuoteFee.PlateCharge> byFee) {
        Objects.requireNonNull(byFee, "byFee");
        requireStatus(QuoteStatus.DRAFT, "send");
        requireNoPriceReview("sent");
        offer = offer.withFees(offer.fees().stream().map(fee -> fee.withPlate(byFee.get(fee.id()))).toList());
    }

    /**
     * SOAT-CODE-8 #2: each plate fee Sales left as prefilled takes what its plates cost now ({@code floorBySku}, the
     * plate fee rule's floor), before the quote is sent - a plate price saved, or a cost corrected, since the draft was
     * edited reaches the quote; a fee Sales typed is kept and judged against the new floor. On a DRAFT not waiting for review.
     */
    public void followPlateCosts(Map<String, java.math.BigDecimal> floorBySku) {
        Objects.requireNonNull(floorBySku, "floorBySku");
        requireStatus(QuoteStatus.DRAFT, "send");
        requireNoPriceReview("sent");
        offer = offer.withFees(offer.fees().stream().map(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE
                && fee.sku() != null ? fee.followingFloor(floorBySku.get(fee.sku().code())) : fee).toList());
    }

    /**
     * What this draft's plates cost moved while Sales were not editing it - a plate price saved, a cost corrected (owner
     * decision 23/12/2026: the system fills the plate fee): {@code added}, the fees of plates to pay for the draft has no
     * line for yet, join it, and a fee left as prefilled or without an amount takes {@code floorBySku}. A fee Sales typed
     * is kept, as at the send. On a DRAFT not waiting for review.
     *
     * @return whether a fee was added or changed
     */
    public boolean takePlateCosts(Map<String, java.math.BigDecimal> floorBySku, List<QuoteFee> added) {
        Objects.requireNonNull(floorBySku, "floorBySku");
        requireStatus(QuoteStatus.DRAFT, "price");
        requireNoPriceReview("priced");
        List<QuoteFee> fees = new ArrayList<>(offer.fees().stream()
                .map(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE && fee.sku() != null
                        ? fee.takingFloor(floorBySku.get(fee.sku().code())) : fee).toList());
        fees.addAll(added);
        if (fees.equals(offer.fees())) {
            return false;
        }
        offer = offer.withFees(fees);
        return true;
    }

    /**
     * SOAT-CODE-12 F4 (QUYET-DINH-16-12 C5): at the approval each plate fee Sales left as prefilled follows the makings
     * still to charge ({@code floorBySku}: what they cost now) - another order may have carried one meanwhile, or the
     * Sales Manager saved a plate price or corrected a cost, and the customer is charged what is still owed. A fee Sales
     * typed is kept, and judged against the floor of the makings still to charge. A fee with no making left is not dropped here: the approval
     * measures the breaks Sales submitted, so the manager returns the quote instead (QuoteService.approvePrice). On a
     * DRAFT waiting for review, before {@link #retakeBands}.
     */
    public void followPlateFeesAtApproval(Map<String, java.math.BigDecimal> floorBySku) {
        Objects.requireNonNull(floorBySku, "floorBySku");
        requireStatus(QuoteStatus.DRAFT, "approve");
        requirePriceReview();
        offer = offer.withFees(offer.fees().stream()
                .map(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE && fee.sku() != null
                        ? fee.followingFloor(floorBySku.get(fee.sku().code())) : fee)
                .toList());
    }

    /**
     * Owner decision D1: the bands and plate charges measured again at the approval, in place of those taken at the
     * submission - while the quote still waits for review, a DRAFT, and stored before {@link #approvePrice} moves its
     * status (the freeze triggers refuse them on a quote that is not a draft). Only the bands move: the breaks, their
     * prices and the fees' amounts are what was submitted.
     */
    public void retakeBands(Map<UUID, Map<Integer, BandSnapshot>> byLine, Map<UUID, QuoteFee.PlateCharge> byFee) {
        Objects.requireNonNull(byLine, "byLine");
        Objects.requireNonNull(byFee, "byFee");
        requireStatus(QuoteStatus.DRAFT, "approve");
        requirePriceReview();
        for (QuoteLine line : offer.lines()) {
            line.takeBands(byLine.getOrDefault(line.id(), Map.of()));
        }
        offer = offer.withFees(offer.fees().stream().map(fee -> fee.withPlate(byFee.get(fee.id()))).toList());
    }

    /**
     * B2.3 (KE-HOACH 3.5): a line still unpriced takes its suggested price once its SKU has a cost - on a draft not
     * waiting for approval only; a line Sales priced is never touched.
     *
     * @return whether the line was priced (false: it is priced already, or not on the quote)
     */
    public boolean priceUnpricedLine(UUID lineId, PriceTier tier) {
        requireStatus(QuoteStatus.DRAFT, "price");
        requireNoPriceReview("priced");
        for (QuoteLine line : offer.lines()) {
            if (line.id().equals(lineId) && !line.priced() && !line.legacy()) {
                line.priceFrom(tier);
                return true;
            }
        }
        return false;
    }

    /**
     * The bands cleared: the quote is a draft again - reopened, taken back, its review rejected or withdrawn - and is
     * measured afresh against the costs and the policy of its next send (BR-Q12: a draft follows a change at once).
     */
    private void clearBands() {
        offer.lines().forEach(QuoteLine::clearBands);
        if (offer.fees().stream().anyMatch(fee -> fee.plate() != null)) {
            offer = offer.withFees(offer.fees().stream().map(fee -> fee.withPlate(null)).toList());
        }
    }

    /**
     * What a quote must be to go to the customer: carton lines, priced and taxed, valid ahead, at or above the MOQ
     * ({@link #requireOfferReady}); drawn from a pricing request and delivered to its address
     * ({@link #requireDeliveryPlan}). {@code quote_send_ready()} states them again; the service adds what needs a
     * lookup (the request not superseded, the costs in force).
     */
    private void requireSendable(Instant now) {
        requireOfferReady(now);
        requireDeliveryPlan();
    }

    /**
     * D9 (quote rework 18/12): a quote goes to the customer only drawn from a pricing request - an old quote taken back
     * is drawn up again from a new request (2.4, 2.5) - and with the address the goods go to, which the customer accepts
     * with the offer (VC-8). There is no origin warehouse nor shipping surcharge any more: the unit cost carries the
     * freight. {@code quote_send_ready()} says it again at the transition.
     */
    public void requireDeliveryPlan() {
        if (pricingRequestId == null) {
            throw new BusinessException(ErrorCode.PRICING_REQUEST_NOT_COSTED, ("Quote %s was drawn up before quotes "
                    + "came from pricing requests: draw it up again from one").formatted(quoteNumber), List.of(),
                    Map.<String, Object>of("status", "NONE"));
        }
        if (offer.deliveryAddress() == null) {
            throw new BusinessException(ErrorCode.QUOTE_DELIVERY_ADDRESS_REQUIRED, "Quote %s has no delivery address"
                    .formatted(quoteNumber)).localized("refusal.quote.deliveryAddressRequired", quoteNumber);
        }
    }

    /**
     * What any offer must be to go to the customer, before its shipping: carton lines, priced and taxed, valid ahead,
     * at or above the MOQ. Public so the service can say the shipping refusals in their order (HOP-DONG-API §3.3 Q5).
     */
    public void requireOfferReady(Instant now) {
        requireCartonLines("sent");
        offer.requireMoq();
        for (QuoteLine line : offer.lines()) {
            if (!line.priced()) {
                throw new BusinessException(ErrorCode.QUOTE_NOT_PRICED,
                        "Quote %s line %d has no price yet; enter its tiers before sending".formatted(quoteNumber,
                                line.lineNo())).localized("refusal.quote.lineNotPriced", quoteNumber, line.lineNo());
            }
        }
        // 14 §4.1 step 3 (4B-3): every fee line has its amount, every line and fee line its VAT rate.
        for (QuoteFee fee : offer.fees()) {
            if (!fee.priced()) {
                throw new BusinessException(ErrorCode.QUOTE_NOT_PRICED, ("Quote %s: the %s of %s has no amount yet; "
                        + "enter it before sending").formatted(quoteNumber, fee.kind(), fee.sku().code()))
                        .localized("refusal.quote.feeNotPriced", quoteNumber, fee.kind(), fee.sku().code());
            }
        }
        for (QuoteLine line : offer.lines()) {
            if (line.taxRate() == null) {
                throw new BusinessException(ErrorCode.QUOTE_TAX_CLASS_MISSING, ("Quote %s line %d: the product of %s "
                        + "has no tax class; set it before sending").formatted(quoteNumber, line.lineNo(),
                        line.sku().code())).localized("refusal.quote.lineTaxClassMissing", quoteNumber, line.lineNo(),
                        line.sku().code());
            }
        }
        for (QuoteFee fee : offer.fees()) {
            if (fee.taxRate() == null) {
                throw new BusinessException(ErrorCode.QUOTE_TAX_CLASS_MISSING, ("Quote %s: the product of %s has no "
                        + "tax class, so its plate fee has no VAT rate; set it before sending").formatted(quoteNumber,
                        fee.sku().code())).localized("refusal.quote.feeTaxClassMissing", quoteNumber, fee.sku().code());
            }
        }
        if (!offer.validUntil().isAfter(now)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Quote " + quoteNumber + " would be sent expired")
                    .localized("refusal.quote.sentExpired", quoteNumber, VALID_UNTIL.format(offer.validUntil()));
        }
    }

    private void requireNoPriceReview(String verb) {
        if (priceReviewPending) {
            throw new BusinessException(ErrorCode.QUOTE_PRICE_REVIEW_PENDING, ("Quote %s is waiting for its prices to "
                    + "be approved: it is not %s; withdraw it first").formatted(quoteNumber, verb))
                    .localized("refusal.quote.priceReviewPending", quoteNumber);
        }
    }

    private void requirePriceReview() {
        if (!priceReviewPending) {
            throw new BusinessException(ErrorCode.QUOTE_PRICE_REVIEW_NOT_PENDING,
                    "Quote %s is not waiting for its prices to be approved".formatted(quoteNumber))
                    .localized("refusal.quote.priceReviewNotPending", quoteNumber);
        }
    }

    /**
     * SENT → ACCEPTED within the validity (BR-ORD-008), at the cartons Sales proposed and at each line's break for them
     * (14 BR-07). VC-16 (owner, 2026-12-01): the customer no longer picks another number - the vehicles, the batches and
     * the shipping fee were reckoned on exactly these cartons, so a different number would make them wrong. A line named
     * at other cartons is refused ({@code QUOTE_ACCEPTANCE_CARTONS_FIXED}); the customer asks for changes and Sales send
     * a new revision. Applies to every quote, those sent before included. The request keeps its shape: a line named at
     * its proposed cartons is accepted.
     *
     * @param cartons per line id; a line not named is accepted at its proposed cartons, a line named must say them
     */
    public void accept(Map<UUID, Integer> cartons, UUID by, Instant now) {
        Objects.requireNonNull(by, "by");
        requireAnswerable(now, QuoteStatus.ACCEPTED);
        requireCartonLines("accepted");
        Map<UUID, Integer> asked = cartons == null ? Map.of() : cartons;
        var known = new HashSet<UUID>();
        offer.lines().forEach(line -> known.add(line.id()));
        for (UUID lineId : asked.keySet()) {
            if (!known.contains(lineId)) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Line " + lineId + " is not on quote " + quoteNumber)
                        .localized("refusal.quote.lineNotOnQuote", quoteNumber);
            }
        }
        Map<UUID, Integer> chosen = new HashMap<>();
        for (int i = 0; i < offer.lines().size(); i++) {
            QuoteLine line = offer.lines().get(i);
            int quantity = asked.getOrDefault(line.id(), line.quantity());
            if (quantity != line.quantity()) {
                throw new BusinessException(ErrorCode.QUOTE_ACCEPTANCE_CARTONS_FIXED, ("Quote %s line %d is offered at "
                        + "%d cartons, not %d: the quantities are set by Sales").formatted(quoteNumber, line.lineNo(),
                        line.quantity(), quantity), List.of(com.stockflow.common.api.FieldError.localized(
                        "lines[" + i + "].cartons", "the cartons offered, " + line.quantity(), null,
                        "refusal.quote.acceptanceCartonsOffered", line.quantity())))
                        .localized("refusal.quote.acceptanceCartonsFixed", quoteNumber, line.lineNo(), line.quantity(),
                                quantity);
            }
            chosen.put(line.id(), quantity);
        }
        Map<String, Integer> bySku = quantityBySku(offer.lines(), line -> chosen.get(line.id()));
        for (QuoteLine line : offer.lines()) {
            line.priceFor(bySku.get(line.sku().code()));   // refuses below the MOQ before anything changes
        }
        offer.lines().forEach(line -> line.accept(chosen.get(line.id()), bySku.get(line.sku().code())));
        status = QuoteStatus.ACCEPTED;
        respondedAt = now;
        respondedBy = by;
    }

    /** SENT → CHANGES_REQUESTED within the validity, saying what to change. */
    public void requestChanges(String feedback, UUID by, Instant now) {
        Objects.requireNonNull(by, "by");
        String text = feedback == null ? "" : feedback.strip();
        if (text.isEmpty() || text.length() > MAX_TEXT) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Asking for changes must say what to change, in at most " + MAX_TEXT + " characters")
                    .localized("refusal.quote.feedbackRequired", MAX_TEXT);
        }
        requireAnswerable(now, QuoteStatus.CHANGES_REQUESTED);
        status = QuoteStatus.CHANGES_REQUESTED;
        respondedAt = now;
        respondedBy = by;
        customerFeedback = text;
    }

    /**
     * SENT → CHANGES_REQUESTED by the system for the customer, who asked to merge designs into the quote (flow audit
     * 2026-12-03 §4.3, Q2): the same move as their own {@link #requestChanges}, with what they asked in words - cut to
     * what the feedback holds, since the ask itself is kept whole on the request.
     */
    public void requestChangesForMerge(String feedback, UUID by, Instant now) {
        String text = feedback == null ? "" : feedback.strip();
        requestChanges(text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT - 1) + "…" : text, by, now);
    }

    /**
     * CHANGES_REQUESTED → DRAFT, the next revision. The feedback stays on the history row of the
     * request; the quote row starts the new revision clean.
     */
    public void reopen() {
        move(QuoteStatus.DRAFT, "revise");
        revision = Math.incrementExact(revision);
        respondedAt = null;
        respondedBy = null;
        customerFeedback = null;
        offer.lines().forEach(QuoteLine::clearAcceptance);
        clearBands();
        revisionCause = RevisionCause.CUSTOMER_CHANGES;
        revisionNote = null;
    }

    /**
     * SENT → DRAFT: Sales take a sent quote back to change it (flow audit 2026-12-03 §5, decision Q4), with a reason the
     * customer reads. The next revision, like {@link #reopen}; {@code sentAt} stays, so the customer keeps reading the
     * offer last sent while Sales revise it ({@link #revisingSentQuote}). A quote past its validity is not taken back:
     * it has expired, and a new quote is drawn up instead.
     */
    public void withdraw(String reason, Instant now) {
        Objects.requireNonNull(now, "now");
        String text = reason == null ? "" : reason.strip();
        if (text.isEmpty() || text.length() > MAX_CANCELLATION_REASON) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Taking a quote back must say why, in at most " + MAX_CANCELLATION_REASON + " characters")
                    .localized("refusal.quote.withdrawalReasonRequired", MAX_CANCELLATION_REASON);
        }
        requireStatus(QuoteStatus.SENT, "withdraw");
        if (!now.isBefore(offer.validUntil())) {
            throw new BusinessException(ErrorCode.QUOTE_EXPIRED,
                    "Quote %s was valid until %s".formatted(quoteNumber, offer.validUntil()))
                    .localized("refusal.quote.expired", quoteNumber, VALID_UNTIL.format(offer.validUntil()));
        }
        move(QuoteStatus.DRAFT, "withdraw");
        revision = Math.incrementExact(revision);
        offer.lines().forEach(QuoteLine::clearAcceptance);
        clearBands();
        revisionCause = RevisionCause.SALES_WITHDRAWN;
        revisionNote = text;
    }

    private void clearRevisionCause() {
        revisionCause = null;
        revisionNote = null;
    }

    /** SENT → EXPIRED once the validity has passed; false when there is nothing to expire. */
    public boolean expire(Instant now) {
        if (status != QuoteStatus.SENT || now.isBefore(offer.validUntil())) {
            return false;
        }
        status = QuoteStatus.EXPIRED;
        return true;
    }

    /**
     * Cancelled with a reason the customer reads too: a DRAFT (the first nobody saw; for a later revision the customer
     * sees the quote end with the offer they were last sent - the service's view) or - Sales' service decides when -
     * an ACCEPTED one. A SENT or CHANGES_REQUESTED quote is not cancelled: it is answered, revised or expires.
     */
    public void cancel(String reason) {
        String text = reason == null ? "" : reason.strip();
        if (text.isEmpty() || text.length() > MAX_CANCELLATION_REASON) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "A cancellation must say why, in at most " + MAX_CANCELLATION_REASON + " characters")
                    .localized("refusal.quote.cancellationReasonRequired", MAX_CANCELLATION_REASON);
        }
        move(QuoteStatus.CANCELLED, "cancel");
        cancellationReason = text;
        clearRevisionCause();
        priceReviewPending = false;   // cancelled while it waited, it waits no more (the service closes the review)
    }

    /**
     * §6.5: its order was cancelled, so a supplement still open goes with it - whatever its state short of applied:
     * nothing remains for the customer to answer, nor for Sales to send. A supplement already applied, or ended, stays as
     * it is.
     *
     * @return whether it was open and is cancelled now
     */
    public boolean cancelWithOrder(String reason) {
        requireSupplement();
        if (status != QuoteStatus.DRAFT && status != QuoteStatus.SENT && status != QuoteStatus.CHANGES_REQUESTED
                && status != QuoteStatus.ACCEPTED) {
            return false;
        }
        String text = reason == null ? "" : reason.strip();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("A cancellation says why");
        }
        status = QuoteStatus.CANCELLED;
        cancellationReason = text.length() > MAX_CANCELLATION_REASON ? text.substring(0, MAX_CANCELLATION_REASON) : text;
        clearRevisionCause();
        priceReviewPending = false;
        return true;
    }

    /** §6: whether this is a supplementary quote; it is applied to its order when accepted, never converted. */
    public boolean isSupplement() { return supplement != null; }

    public Kind kind() { return supplement == null ? Kind.STANDARD : Kind.SUPPLEMENT; }

    /** §6: what makes it a supplement; null on a standard quote. */
    public Supplement supplement() { return supplement; }

    /** §6: the order lines a supplement removes; empty on a standard quote. */
    public List<QuoteLineRemoval> removals() { return removals; }

    /**
     * B3.1 (BR-Q23; THIET-KE c.11): the earlier quote or order of the same customer a new draft was drawn up again from
     * ("Báo giá lại") - exactly one of the two. {@code ck_quote_requote_source} says it again.
     */
    public record RequotedFrom(UUID quoteId, UUID orderId) {

        public RequotedFrom {
            if ((quoteId == null) == (orderId == null)) {
                throw new IllegalArgumentException("A quote is drawn up again from one quote or one order");
            }
        }

        public static RequotedFrom quote(UUID quoteId) {
            return new RequotedFrom(Objects.requireNonNull(quoteId, "quoteId"), null);
        }

        public static RequotedFrom order(UUID orderId) {
            return new RequotedFrom(null, Objects.requireNonNull(orderId, "orderId"));
        }
    }

    /** B3.1: null unless the quote was drawn up again from an earlier one. */
    private RequotedFrom requotedFrom;

    /** B3.1: where the quote was drawn up again from; null for a quote drawn up afresh. */
    public RequotedFrom requotedFrom() { return requotedFrom; }

    /**
     * B3.1: names the source a new draft was drawn up again from - and the source a quote read back carries. Set once,
     * never changed ({@code tg_quote_requote_source_fixed}); a supplement is never one, nor is a quote its own source.
     */
    public Quote requotedFrom(RequotedFrom from) {
        Objects.requireNonNull(from, "from");
        if (requotedFrom != null && !requotedFrom.equals(from)) {
            throw new IllegalStateException("Quote " + quoteNumber + " was drawn up again from another source");
        }
        if (supplement != null) {
            throw new IllegalArgumentException("A supplement is not drawn up again from a quote or an order");
        }
        if (id.equals(from.quoteId())) {
            throw new IllegalArgumentException("A quote is not drawn up again from itself");
        }
        this.requotedFrom = from;
        return this;
    }

    /** ACCEPTED → CONVERTED: the one sales order this quote became. */
    public void convert(UUID orderId, Instant now) {
        Objects.requireNonNull(orderId, "orderId");
        Objects.requireNonNull(now, "now");
        requireCartonLines("converted");
        if (supplement != null && !supplement.amendsOrderId().equals(orderId)) {
            throw new IllegalArgumentException("A supplement is applied to the order it amends");
        }
        move(QuoteStatus.CONVERTED, "convert");
        convertedOrderId = orderId;
        convertedAt = now;
    }

    /** QD-16: a quote on blanks and designs, drafted before 4B-2, is kept to read. */
    private void requireCartonLines(String verb) {
        if (offer.legacy()) {
            throw new BusinessException(ErrorCode.QUOTE_LINES_LEGACY, ("Quote %s was drafted on blanks and designs, "
                    + "before the customer's own SKUs: it is not %s. Revise a draft onto the customer's SKUs, or draft "
                    + "a new quote").formatted(quoteNumber, verb)).localized("refusal.quote.legacy", quoteNumber);
        }
    }

    private void requireAnswerable(Instant now, QuoteStatus target) {
        Objects.requireNonNull(now, "now");
        if (status == QuoteStatus.SENT && !now.isBefore(offer.validUntil())) {
            throw new BusinessException(ErrorCode.QUOTE_EXPIRED,
                    "Quote %s was valid until %s".formatted(quoteNumber, offer.validUntil()))
                    .localized("refusal.quote.expired", quoteNumber, VALID_UNTIL.format(offer.validUntil()));
        }
        if (!status.canTransitionTo(target)) {
            throw transition("answer", target);
        }
    }

    private void requireStatus(QuoteStatus expected, String verb) {
        if (status != expected) {
            throw transition(verb, expected == QuoteStatus.DRAFT && "send".equals(verb) ? QuoteStatus.SENT : expected);
        }
    }

    private void move(QuoteStatus target, String verb) {
        if (!status.canTransitionTo(target)) {
            throw transition(verb, target);
        }
        status = target;
    }

    private BusinessException transition(String verb, QuoteStatus target) {
        return new BusinessException(ErrorCode.INVALID_QUOTE_TRANSITION,
                "Cannot %s quote %s: it is %s, not a state that leads to %s".formatted(verb, quoteNumber, status, target))
                .localized("refusal.quote.transition." + verb, quoteNumber, status);
    }

    public UUID id() { return id; }
    public String quoteNumber() { return quoteNumber; }
    public UUID requestId() { return requestId; }
    public UUID customerId() { return customerId; }
    public QuoteStatus status() { return status; }
    public int revision() { return revision; }
    public Offer offer() { return offer; }
    public Instant sentAt() { return sentAt; }

    /** 14 BR-10: whether this draft waits for the Sales Manager to approve its prices. */
    public boolean priceReviewPending() { return priceReviewPending; }

    /**
     * Whether the customer has been shown this quote: everything once sent - an accepted quote Sales cancelled
     * included, so the customer sees what became of it, and a revision Sales is writing after the customer asked for
     * changes - but not a first draft, nor one cancelled before it was sent.
     */
    public boolean seenByCustomer() {
        return status.seenByCustomer() || (status == QuoteStatus.CANCELLED || status == QuoteStatus.DRAFT) && sentAt != null;
    }

    /**
     * A revision Sales reopened after the customer asked for changes and has not sent yet (14 §4.1 step 4). The customer
     * still has the quote: they see the offer they were last sent and their request, never the working draft, and
     * answer nothing until the new revision is sent.
     */
    public boolean revisingSentQuote() {
        return status == QuoteStatus.DRAFT && sentAt != null;
    }
    public UUID sentBy() { return sentBy; }
    /** 14 BR-26: the customer's Sales owner when the quote was drawn up; null when it had none. */
    public UUID salesOwnerId() { return salesOwnerId; }
    public UUID projectId() { return projectId; }
    public boolean legacyNoProject() { return legacyNoProject; }
    public RevisionCause revisionCause() { return revisionCause; }
    public String revisionNote() { return revisionNote; }
    public Instant respondedAt() { return respondedAt; }
    public UUID respondedBy() { return respondedBy; }
    public String customerFeedback() { return customerFeedback; }
    public String cancellationReason() { return cancellationReason; }
    public UUID convertedOrderId() { return convertedOrderId; }
    public Instant convertedAt() { return convertedAt; }
}
