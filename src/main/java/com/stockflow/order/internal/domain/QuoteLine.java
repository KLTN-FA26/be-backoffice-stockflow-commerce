package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * One quoted line: cartons of one of the customer's own SKUs, with its price breaks (kltn-docs 14 BR-04, BR-07,
 * BR-08; team plan 4B-2), and how its cartons are shipped: per delivery batch (VC-10), the surcharge per carton Sales
 * charge (VC-2) and, once sent, the budget of one carton (VC-11).
 *
 * <p><b>Ordered by the carton, priced by the piece.</b> The line counts whole cartons; each carton holds
 * {@link #unitsPerCarton()} pieces - the factor of the SKU's carton unit when the line was written, fixed on the line,
 * so a later carton spec does not move a quote already made (14 BR-08, 01 BR-10). Price breaks start at a number of
 * cartons and price one piece; the line's total is cartons x pieces per carton x price. The lowest break is the
 * minimum order in cartons (BR-07). Breaks are read at the quote's total cartons of the SKU; a SKU is on a quote once
 * (BR-22), so that is the line's own cartons.</p>
 *
 * <p><b>Lines drafted before 4B-2</b> name a blank, the customer's design printed on it and a number of units
 * ({@link Measure#UNIT}); their breaks start at units. They are kept as they were, to read (QD-16): such a line counts
 * one piece per "carton", so every total below is right for it too, and {@link Quote} refuses to send, accept or
 * convert a quote holding one. Sales replaces its lines with the customer's own SKUs.</p>
 *
 * <p>What the customer accepted - the cartons Sales proposed (VC-16: the customer no longer picks another number) and
 * the price of its break - is fixed on the line at acceptance and never recomputed: the order is placed at that price
 * even if the breaks were read differently later.</p>
 */
public final class QuoteLine {

    /** {@code print_spec VARCHAR(2000)}, on a line drafted before 4B-2. */
    public static final int MAX_PRINT_SPEC = 2000;
    /** Pieces on one line: keeps line totals inside {@code NUMERIC(19, 4)} order amounts ({@code ck_quote_line_cartons}). */
    public static final int MAX_UNITS = 10_000_000;

    /** What a line counts. */
    public enum Measure {
        /** Whole cartons of the customer's own SKU: every line Sales writes now. */
        CARTON,
        /** Units of a blank printed with a design: a line drafted before 4B-2, read only. */
        UNIT
    }

    private final UUID id;
    private final int lineNo;
    private final Measure measure;
    private final Sku sku;
    private final UUID uomConversionId;
    private final int unitsPerCarton;
    private final UUID designSnapshotId;
    private final String printSpec;
    private final int quantity;
    /** Replaced only to take or clear the bands of the breaks (B2.3): the prices themselves change by a revision. */
    private List<PriceTier> tiers;
    private final String taxClass;
    private final java.math.BigDecimal taxRate;
    private Integer acceptedQuantity;
    private Money acceptedUnitPrice;
    /** VC-10: the line's cartons in each planned delivery batch; null on a line saved before, and on a legacy line. */
    private final List<Integer> batchCartons;
    /** VC-2: what Sales charge per carton for the shipping, whole VND; null until set (the quote is not sent so). */
    private final java.math.BigDecimal shippingSurchargePerCarton;
    /** Flow audit 2026-12-03 §6: on a supplementary quote, what the line does to the order; null on a standard quote. */
    private Amendment amendment;
    /** Pricing plan 2026-12-03 section 4: a surcharge per carton with its reason; null when the line has none. */
    private CartonSurcharge cartonSurcharge;
    private UUID pricingRequestLineId;

    /**
     * What a line of a supplementary quote does to the order it amends (§6): a supplement holds the whole order after
     * the change, so a line the customer leaves alone is there too, as KEEP - every rule of an offer (the derived
     * shipping fee, the batches, the freight estimate) then runs on the order the customer will have.
     */
    public enum LineRole { KEEP, CHANGE, ADD }

    /**
     * @param role            KEEP, CHANGE or ADD
     * @param orderLineId     the order line a KEEP / CHANGE line continues; null for ADD, and once that line is gone
     * @param cartonsBefore   its cartons when the supplement was drawn up; null for ADD
     * @param unitPriceBefore its price of one piece then; null for ADD
     */
    public record Amendment(LineRole role, UUID orderLineId, Integer cartonsBefore, java.math.BigDecimal unitPriceBefore) {

        public Amendment {
            java.util.Objects.requireNonNull(role, "role");
            if (role == LineRole.ADD && (orderLineId != null || cartonsBefore != null || unitPriceBefore != null)) {
                throw new IllegalArgumentException("An added line continues no order line");
            }
            if (role != LineRole.ADD && (cartonsBefore == null || cartonsBefore < 1 || unitPriceBefore == null
                    || unitPriceBefore.signum() < 0)) {
                throw new IllegalArgumentException("A kept or changed line says what the order line was");
            }
        }

        public static Amendment added() {
            return new Amendment(LineRole.ADD, null, null, null);
        }
    }

    private QuoteLine(UUID id, int lineNo, Measure measure, Sku sku, UUID uomConversionId, int unitsPerCarton,
                      UUID designSnapshotId, String printSpec, int quantity, List<PriceTier> tiers,
                      Integer acceptedQuantity, Money acceptedUnitPrice, String taxClass,
                      java.math.BigDecimal taxRate, List<Integer> batchCartons,
                      java.math.BigDecimal shippingSurchargePerCarton) {
        this.id = Objects.requireNonNull(id, "id");
        if (lineNo < 1) {
            throw new IllegalArgumentException("Line numbers start at 1");
        }
        this.lineNo = lineNo;
        this.measure = Objects.requireNonNull(measure, "measure");
        this.sku = Objects.requireNonNull(sku, "sku");
        this.uomConversionId = uomConversionId;
        this.unitsPerCarton = unitsPerCarton;
        this.designSnapshotId = designSnapshotId;
        this.printSpec = printSpec;
        if (quantity < 1 || (long) quantity * unitsPerCarton > MAX_UNITS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Line %d: %d %s is out of range (at most %d pieces)"
                    .formatted(lineNo, quantity, noun(), MAX_UNITS))
                    .localized("refusal.quote.quantityOutOfRange", lineNo, quantity, MAX_UNITS);
        }
        this.quantity = quantity;
        // No tiers = not priced yet. Only a customer's reorder made one (user decision R1), and the reorder went with team
        // plan 5-2; drafts it left are still read back, and the quote refuses to be sent - so accepted or converted -
        // until Sales has priced every line.
        tiers = tiers == null ? List.of() : tiers;
        var seen = new HashSet<Integer>();
        for (PriceTier tier : tiers) {
            if (!seen.add(tier.minQuantity())) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                        "Line %d has two price tiers starting at %d %s".formatted(lineNo, tier.minQuantity(), noun()))
                        .localized("refusal.quote.tierTwice", lineNo, tier.minQuantity());
            }
        }
        this.tiers = tiers.stream().sorted(Comparator.comparingInt(PriceTier::minQuantity)).toList();
        if ((acceptedQuantity == null) != (acceptedUnitPrice == null)) {
            throw new IllegalArgumentException("An accepted line has both its quantity and its price");
        }
        this.acceptedQuantity = acceptedQuantity;
        this.acceptedUnitPrice = acceptedUnitPrice;
        if ((taxClass == null) != (taxRate == null) || (taxClass != null && measure == Measure.UNIT)) {
            throw new IllegalArgumentException("A carton line has its tax class and rate, or neither; a legacy line none");
        }
        this.taxClass = taxClass;
        this.taxRate = taxRate == null ? null : Vat.rate(taxRate);
        if (measure == Measure.UNIT && (batchCartons != null || shippingSurchargePerCarton != null)) {
            throw new IllegalArgumentException("A legacy line has no batches or surcharge");
        }
        this.batchCartons = batchCartons == null ? null : batches(lineNo, quantity, batchCartons);
        this.shippingSurchargePerCarton = shippingSurchargePerCarton == null ? null
                : surcharge(lineNo, shippingSurchargePerCarton);
    }

    /** The most a carton is charged for its shipping (O-21): {@code ck_quote_line_shipping_surcharge}. */
    public static final java.math.BigDecimal MAX_SURCHARGE = java.math.BigDecimal.valueOf(10_000_000);

    /**
     * VC-10, rule 2 of HOP-DONG-API §1.2 for one line ({@code ck_quote_line_batch_cartons}): 1 to 20 figures, none
     * negative, adding up to the line's cartons. How many figures the quote's batch count asks for is the offer's rule.
     */
    private static List<Integer> batches(int lineNo, int cartons, List<Integer> split) {
        long sum = 0;
        boolean negative = false;
        for (Integer figure : split) {
            if (figure == null || figure < 0) {
                negative = true;
            } else {
                sum += figure;
            }
        }
        if (split.isEmpty() || split.size() > DeliveryBatchSplit.MAX_BATCHES || negative || sum != cartons) {
            // The field the form shows it on (HOP-DONG-API §1.2): a draft numbers its lines from 1 in request order.
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Line %d: the batches add up to %d cartons, not %d"
                    .formatted(lineNo, sum, cartons), List.of(com.stockflow.common.api.FieldError.localized(
                    "lines[" + (lineNo - 1) + "].batchCartons", "Line %d: the batches add up to %d cartons, not %d"
                    .formatted(lineNo, sum, cartons), "batchCartonsSum", "refusal.quote.batchCartonsSum", lineNo, sum,
                    cartons))).localized("refusal.quote.batchCartonsSum", lineNo, sum, cartons);
        }
        return List.copyOf(split);
    }

    /** VC-2, O-21: whole VND, 0 to 10 000 000 ({@code ck_quote_line_shipping_surcharge}). */
    private static java.math.BigDecimal surcharge(int lineNo, java.math.BigDecimal amount) {
        if (amount.signum() < 0 || amount.compareTo(MAX_SURCHARGE) > 0 || amount.stripTrailingZeros().scale() > 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("Line %d: a shipping surcharge per carton is "
                    + "whole VND from 0 to %s").formatted(lineNo, MAX_SURCHARGE.toPlainString()),
                    List.of(com.stockflow.common.api.FieldError.localized("lines[" + (lineNo - 1)
                            + "].shippingSurchargePerCarton", "whole VND from 0 to " + MAX_SURCHARGE.toPlainString(),
                            null, "refusal.quote.surchargeRange", lineNo, MAX_SURCHARGE.toPlainString())))
                    .localized("refusal.quote.surchargeRange", lineNo, MAX_SURCHARGE.toPlainString());
        }
        return amount.setScale(0, java.math.RoundingMode.UNNECESSARY);
    }

    /** A carton line without its VAT rate yet (its product has no tax class): as {@link #carton(UUID, int, Sku,
     *  UUID, int, int, List, Integer, Money, String, java.math.BigDecimal)} with none. */
    public static QuoteLine carton(UUID id, int lineNo, Sku sku, UUID uomConversionId, int unitsPerCarton, int cartons,
                                   List<PriceTier> tiers, Integer acceptedCartons, Money acceptedUnitPrice) {
        return carton(id, lineNo, sku, uomConversionId, unitsPerCarton, cartons, tiers, acceptedCartons,
                acceptedUnitPrice, null, null);
    }

    /**
     * A line of cartons of the customer's own SKU.
     *
     * @param uomConversionId the SKU's carton unit
     * @param unitsPerCarton  its factor now, fixed on the line; a carton holds more than one piece (01 BR-03)
     * @param taxClass        its product's tax class, copied with the price (14 BR-21); null while the product has
     *                        none - the quote is then not sent
     * @param taxRate         that class's VAT rate, a percentage
     */
    public static QuoteLine carton(UUID id, int lineNo, Sku sku, UUID uomConversionId, int unitsPerCarton, int cartons,
                                   List<PriceTier> tiers, Integer acceptedCartons, Money acceptedUnitPrice,
                                   String taxClass, java.math.BigDecimal taxRate) {
        return carton(id, lineNo, sku, uomConversionId, unitsPerCarton, cartons, tiers, acceptedCartons,
                acceptedUnitPrice, taxClass, taxRate, null, null);
    }

    /**
     * A line of cartons of the customer's own SKU with its shipping (shipping fee plan 2026-12-01).
     *
     * @param batchCartons               VC-10: its cartons per planned delivery batch; null when none was set
     * @param shippingSurchargePerCarton VC-2: whole VND 0..10 000 000; null until Sales set it
     */
    public static QuoteLine carton(UUID id, int lineNo, Sku sku, UUID uomConversionId, int unitsPerCarton, int cartons,
                                   List<PriceTier> tiers, Integer acceptedCartons, Money acceptedUnitPrice,
                                   String taxClass, java.math.BigDecimal taxRate, List<Integer> batchCartons,
                                   java.math.BigDecimal shippingSurchargePerCarton) {
        Objects.requireNonNull(uomConversionId, "uomConversionId");
        if (unitsPerCarton < 2) {
            throw new BusinessException(ErrorCode.CARTON_SPEC_MISSING,
                    "%s: a carton holds more than one piece, not %d".formatted(sku.code(), unitsPerCarton))
                    .localized("refusal.quote.cartonOfOne", sku.code(), unitsPerCarton);
        }
        return new QuoteLine(id, lineNo, Measure.CARTON, sku, uomConversionId, unitsPerCarton, null, null, cartons,
                tiers, acceptedCartons, acceptedUnitPrice, taxClass, taxRate, batchCartons,
                shippingSurchargePerCarton);
    }

    /** A line drafted before 4B-2, as its row keeps it: a blank, a design, units (QD-16). */
    public static QuoteLine legacy(UUID id, int lineNo, Sku blankSku, UUID designSnapshotId, String printSpec,
                                   int units, List<PriceTier> tiers, Integer acceptedUnits, Money acceptedUnitPrice) {
        Objects.requireNonNull(designSnapshotId, "designSnapshotId");
        String spec = printSpec == null || printSpec.isBlank() ? null : printSpec.strip();
        if (spec != null && spec.length() > MAX_PRINT_SPEC) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "A print specification is at most " + MAX_PRINT_SPEC + " characters")
                    .localized("refusal.quote.printSpecTooLong", MAX_PRINT_SPEC);
        }
        return new QuoteLine(id, lineNo, Measure.UNIT, blankSku, null, 1, designSnapshotId, spec, units, tiers,
                acceptedUnits, acceptedUnitPrice, null, null, null, null);
    }

    /** Whether the line was drafted before 4B-2 on a blank and a design: kept to read (QD-16). */
    public boolean legacy() {
        return measure == Measure.UNIT;
    }

    /** Whether Sales has priced the line; a reorder drafted before team plan 5-2 may have started without (R1). */
    public boolean priced() {
        return !tiers.isEmpty();
    }

    /** The minimum order, in the line's measure: where the lowest price break starts. */
    public int moq() {
        requirePriced();
        return tiers.getFirst().minQuantity();
    }

    /**
     * The price of one piece at {@code quantity} (cartons; units on a legacy line): the break with the highest start
     * not above it. Server-side only; a price sent by a client is never used.
     */
    public Money priceFor(int quantity) {
        requirePriced();
        if ((long) quantity * unitsPerCarton > MAX_UNITS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Line %d: %d %s is more than %d pieces"
                    .formatted(lineNo, quantity, noun(), MAX_UNITS))
                    .localized("refusal.quote.quantityOutOfRange", lineNo, quantity, MAX_UNITS);
        }
        if (quantity < moq()) {
            throw belowMoq(lineNo, sku.code(), quantity, moq(),
                    "Line %d: %d %s is below its MOQ of %d".formatted(lineNo, quantity, noun(), moq()));
        }
        Money price = tiers.getFirst().unitPrice();
        for (PriceTier tier : tiers) {
            if (tier.minQuantity() <= quantity) {
                price = tier.unitPrice();
            }
        }
        return price;
    }

    /**
     * The price a view shows at {@code quantity}: {@link #priceFor}, except below the MOQ, where it is the lowest break's
     * price as the quote holds it instead of a refusal. The MOQ is a rule for writing a quote, not for reading one: a
     * quote kept from before a tier changed (the WF-05 demo seed holds 5-carton lines under a 20-carton break) must still
     * open and still list, at what it says (owner decision, WF-02 r6 question 1).
     */
    public Money shownPriceFor(int quantity) {
        requirePriced();
        return quantity < moq() ? tiers.getFirst().unitPrice() : priceFor(quantity);
    }

    /** {@code quantity} (cartons; units on a legacy line) at {@code unitPrice} a piece. */
    public Money total(int quantity, Money unitPrice) {
        return unitPrice.times(Math.multiplyExact(quantity, unitsPerCarton));
    }

    /** @param skuQuantity the quote's accepted total of this line's SKU, which picks the break */
    void accept(int quantity, int skuQuantity) {
        Money price = priceFor(skuQuantity);
        acceptedQuantity = quantity;
        acceptedUnitPrice = price;
    }

    private void requirePriced() {
        if (tiers.isEmpty()) {
            throw new BusinessException(ErrorCode.QUOTE_NOT_PRICED, "Line " + lineNo + " has no price yet")
                    .localized("refusal.quote.linePriceMissing", lineNo);
        }
    }

    /**
     * F-03 (1), 14 BR-07: cartons below the line's MOQ - its lowest tier - are refused, and the refusal shows the MOQ: in
     * the message people read, and as {@code details} ({@code lineNo}, {@code sku}, {@code cartons}, {@code moq}) for a
     * form to put next to the line.
     */
    static BusinessException belowMoq(int lineNo, String sku, int cartons, int moq, String english) {
        return new BusinessException(ErrorCode.QUOTE_BELOW_MOQ, english, List.of(),
                java.util.Map.of("lineNo", lineNo, "sku", sku, "cartons", cartons, "moq", moq),
                "refusal.quote.belowMoq", lineNo, sku, cartons, moq);
    }

    /**
     * The bands the breaks are sent with (B2.3), by the break's first carton; a break not named keeps none. Only the
     * bands move: the breaks and their prices stay as they are.
     */
    void takeBands(java.util.Map<Integer, BandSnapshot> byMinQuantity) {
        tiers = tiers.stream().map(tier -> {
            BandSnapshot band = byMinQuantity.get(tier.minQuantity());
            return band == null ? tier.withoutBand() : tier.withBand(band);
        }).toList();
    }

    /** The breaks with no band: the quote is a draft again, measured afresh at its next send. */
    /**
     * Prices a line still unpriced with one break from its cartons (B2.3: the suggested price, once the SKU has a cost).
     * A line already priced keeps what Sales typed.
     */
    void priceFrom(PriceTier tier) {
        Objects.requireNonNull(tier, "tier");
        if (!tiers.isEmpty()) {
            throw new IllegalStateException("Line " + lineNo + " is already priced");
        }
        if (tier.minQuantity() != quantity || tier.band() != null) {
            throw new IllegalArgumentException("Line " + lineNo + " is priced from its own cartons, without a band");
        }
        tiers = List.of(tier);
    }

    void clearBands() {
        tiers = tiers.stream().map(PriceTier::withoutBand).toList();
    }

    /** Whether a break of the line carries a band. */
    public boolean banded() {
        return tiers.stream().anyMatch(tier -> tier.band() != null);
    }

    void clearAcceptance() {
        acceptedQuantity = null;
        acceptedUnitPrice = null;
    }

    /** "cartons", or "units" on a legacy line: how messages name the line's measure. */
    public String noun() {
        return measure == Measure.CARTON ? "cartons" : "units";
    }

    public UUID id() { return id; }
    public int lineNo() { return lineNo; }
    public Measure measure() { return measure; }
    /** The customer's own SKU; on a legacy line, the blank. */
    public Sku sku() { return sku; }
    /** The SKU's carton unit; null on a legacy line. */
    public UUID uomConversionId() { return uomConversionId; }
    /** Pieces per carton fixed on the line; 1 on a legacy line. */
    public int unitsPerCarton() { return unitsPerCarton; }
    /** The design printed on the blank, on a legacy line; null on a carton line, whose SKU is its design. */
    public UUID designSnapshotId() { return designSnapshotId; }
    /** How the blank is printed, on a legacy line; null on a carton line. */
    public String printSpec() { return printSpec; }
    /** Cartons proposed; units on a legacy line. */
    public int quantity() { return quantity; }
    /** Pieces proposed. */
    public int units() { return quantity * unitsPerCarton; }
    public List<PriceTier> tiers() { return tiers; }
    /** Cartons accepted (units on a legacy line); null until accepted. */
    public Integer acceptedQuantity() { return acceptedQuantity; }
    /** Pieces accepted; null until accepted. */
    public Integer acceptedUnits() { return acceptedQuantity == null ? null : acceptedQuantity * unitsPerCarton; }
    /** The price of one piece the customer accepted; null until accepted. */
    public Money acceptedUnitPrice() { return acceptedUnitPrice; }
    /** Its product's tax class, copied with the price (4B-3); null while the product has none, and on a legacy line. */
    public String taxClass() { return taxClass; }
    /** The VAT rate of {@link #taxClass()}, a percentage; null with it. */
    public java.math.BigDecimal taxRate() { return taxRate; }

    /** VC-10: the line's cartons per planned delivery batch; null when none was set (a line saved before, legacy). */
    public List<Integer> batchCartons() { return batchCartons; }
    /** VC-2: the shipping surcharge per carton Sales set, whole VND; null until set. */
    public java.math.BigDecimal shippingSurchargePerCarton() { return shippingSurchargePerCarton; }

    /** §6: what this line of a supplementary quote does to the order; null on a standard quote. */
    public Amendment amendment() { return amendment; }

    /** Pricing plan section 4: the line's surcharge per carton with its reason; null when it has none. */
    public CartonSurcharge cartonSurcharge() { return cartonSurcharge; }

    /**
     * Pricing plan section 4: puts a surcharge per carton on the line, once - when the offer is drawn up, or read back.
     * Only a carton line carries one ({@code ck_quote_line_carton_surcharge} says it again); null puts none.
     */
    public QuoteLine withCartonSurcharge(CartonSurcharge surcharge) {
        if (surcharge == null) {
            return this;
        }
        if (measure != Measure.CARTON) {
            throw new IllegalArgumentException("Only a carton line carries a surcharge per carton");
        }
        if (cartonSurcharge != null && !cartonSurcharge.equals(surcharge)) {
            throw new IllegalStateException("Line " + lineNo + " already has its surcharge per carton");
        }
        this.cartonSurcharge = surcharge;
        return this;
    }

    /** The line's surcharge over its cartons, whole VND; null when it has none. */
    public java.math.BigDecimal cartonSurchargeAmount() {
        return cartonSurcharge == null ? null : cartonSurcharge.of(quantity);
    }

    /**
     * §6: marks the line as a supplement's, once - when the supplement's offer is drawn up, or read back. A KEEP line is
     * the order line's cartons, as {@code ck_quote_line_keep} says again.
     */
    public QuoteLine amending(Amendment what) {
        java.util.Objects.requireNonNull(what, "what");
        if (amendment != null && !amendment.equals(what)) {
            throw new IllegalStateException("Line " + lineNo + " already says what it does to the order");
        }
        if (what.role() == LineRole.KEEP && what.cartonsBefore() != quantity) {
            throw new IllegalArgumentException("A kept line has the order line's cartons");
        }
        this.amendment = what;
        return this;
    }

    /**
     * Quote rework 18/12 (THIET-KE-BE §1.5): the pricing request line this line prices - its SKU, cartons and batches are
     * that line's and nothing Sales type. Null on a line of a quote drawn up before. Set once, when the offer is drawn
     * from the request or read back.
     */
    public QuoteLine fromPricingRequestLine(UUID requestLineId) {
        if (requestLineId == null) {
            return this;
        }
        if (pricingRequestLineId != null && !pricingRequestLineId.equals(requestLineId)) {
            throw new IllegalStateException("Line " + lineNo + " already prices its pricing request line");
        }
        this.pricingRequestLineId = requestLineId;
        return this;
    }

    /** The pricing request line this line prices; null on a quote of before. */
    public UUID pricingRequestLineId() { return pricingRequestLineId; }

    /** The VAT of {@code net}, the line's total at some price; null while the line has no rate. */
    public Money taxOf(Money net) {
        return taxRate == null ? null : Vat.of(net, taxRate);
    }
}
