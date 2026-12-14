package com.stockflow.invoicing.internal.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;
import java.util.UUID;

/**
 * One line of an e-invoice (plan §1.4; NĐ 254 Điều 10 khoản 1 điểm đ: name, unit, quantity, unit price, amount before
 * tax, rate, tax). Money is in whole dong.
 *
 * <p>The amount is the quantity times the unit price, and the VAT is the amount at the rate rounded half up to the
 * dong, line by line (kltn-docs 14 BR-21): an invoice's tax is the sum of its lines' taxes, never the tax of its sum.
 * Both are computed here and never taken from a caller, so a line cannot disagree with itself; the same arithmetic is
 * {@code ck_einvoice_line_amount}.</p>
 *
 * @param feeKind        which fee a FEE line is; null on a goods line
 * @param orderLineId    the order line a goods line delivers; null on a fee line
 * @param sku            the customer's SKU of a goods line, or the SKU a plate fee is for; null on the shipping fee
 * @param quantity       cartons (or pieces, for a line not ordered in cartons); 1 on a fee line. Below zero only on an
 *                       adjustment that reduces (TT 91 Điều 10 khoản 6 điểm c), never on an original
 * @param unitsPerCarton the pieces in a carton, printed with the name; null when the line is not counted in cartons
 * @param deliveryFailureCaseId the delivery failure case a {@code REDELIVERY_FEE} line is the fee of (WF-05 redelivery
 *                       spec PR 2, 21 BR-16): what makes that line once on the order's invoices in force - its case,
 *                       never its amount; null on every other line
 * @param deliveryFailureDecisionId P8 (15 BR-35, 21 BR-16, GT-30): the decision of a GT case whose fee item this
 *                       redelivery fee line is - a case decided again has a fee per decision, each invoiced once; null
 *                       for a case decided before P7a (one fee per case) and on every other line
 */
public record EInvoiceLine(UUID id, int lineNo, Kind kind, FeeKind feeKind, UUID orderLineId, String sku,
                           String itemName, String unit, int quantity, Integer unitsPerCarton, BigDecimal unitPrice,
                           BigDecimal taxRate, BigDecimal amount, BigDecimal taxAmount, UUID deliveryFailureCaseId,
                           UUID deliveryFailureDecisionId) {

    /**
     * Goods delivered, a fee of the order, or - on an adjustment only - a note: a line of no value saying what an
     * adjustment that changes no money corrects (a wrong tax code, TT 91 Điều 10 khoản 1 điểm b).
     */
    public enum Kind { GOODS, FEE, NOTE }

    /**
     * The order's fee lines (kltn-docs 14 BR-17, BR-20), by the names the order module gives them, and the shipping
     * surcharge of a change of the delivery address after signing (HOP-DONG-API-2 §C3.2): a charge for carriage, taxed
     * and invoiced as the shipping fee is. It names no SKU. {@code REDELIVERY_FEE} (WF-05 redelivery spec PR 2, 21
     * BR-16) is the price of the trip that carried again the goods of a shipment that came back - carriage too, for no
     * SKU, and the one kind that names its delivery failure case.
     */
    /** {@code CARTON_SURCHARGE}: pricing plan 2026-12-03 section 4, a line's surcharge per carton, for its SKU. */
    public enum FeeKind { PLATE_FEE, SHIPPING_FEE, ADDRESS_CHANGE_FEE, REDELIVERY_FEE, CARTON_SURCHARGE }

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    public EInvoiceLine {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(unitPrice, "unitPrice");
        Objects.requireNonNull(taxRate, "taxRate");
        if (lineNo < 1) {
            throw new IllegalArgumentException("Lines are numbered from 1");
        }
        if (itemName == null || itemName.isBlank() || unit == null || unit.isBlank()) {
            throw new IllegalArgumentException("A line names what it is and the unit it is counted in");
        }
        itemName = itemName.strip();
        unit = unit.strip();
        if (kind == Kind.GOODS && (feeKind != null || orderLineId == null || sku == null)) {
            throw new IllegalArgumentException("A goods line names its order line and SKU, and no fee");
        }
        if (kind == Kind.FEE && (feeKind == null || orderLineId != null || unitsPerCarton != null)) {
            throw new IllegalArgumentException("A fee line says which fee, and names no order line or carton");
        }
        if (feeKind == FeeKind.CARTON_SURCHARGE && sku == null) {
            throw new IllegalArgumentException("A carton surcharge is for its SKU");
        }
        if (feeKind == FeeKind.ADDRESS_CHANGE_FEE && sku != null) {
            throw new IllegalArgumentException("An address-change surcharge is for no SKU");
        }
        if ((feeKind == FeeKind.REDELIVERY_FEE) != (deliveryFailureCaseId != null)
                || feeKind == FeeKind.REDELIVERY_FEE && sku != null
                || deliveryFailureDecisionId != null && feeKind != FeeKind.REDELIVERY_FEE) {
            throw new IllegalArgumentException("A redelivery fee line, and only it, names its delivery failure case, "
                    + "and no SKU");
        }
        if (kind == Kind.NOTE && (feeKind != null || orderLineId != null || sku != null || unitsPerCarton != null
                || quantity != 1 || unitPrice.signum() != 0 || taxRate.signum() != 0)) {
            throw new IllegalArgumentException("A note line names nothing sold and is worth nothing");
        }
        if (quantity == 0 || (unitsPerCarton != null && unitsPerCarton < 1)) {
            throw new IllegalArgumentException("A line has a quantity, and a carton holds at least one piece");
        }
        if (unitPrice.signum() < 0 || unitPrice.stripTrailingZeros().scale() > 0) {
            throw new IllegalArgumentException("A unit price is whole dong and not below zero");
        }
        if (taxRate.signum() < 0 || taxRate.compareTo(HUNDRED) >= 0 || taxRate.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException("A VAT rate is 0 to below 100, two decimals at most");
        }
        unitPrice = unitPrice.setScale(0, RoundingMode.UNNECESSARY);
        taxRate = taxRate.setScale(2, RoundingMode.UNNECESSARY);
        BigDecimal expectedAmount = unitPrice.multiply(BigDecimal.valueOf(quantity));
        BigDecimal expectedTax = vat(expectedAmount, taxRate);
        if (amount == null || taxAmount == null || amount.compareTo(expectedAmount) != 0
                || taxAmount.compareTo(expectedTax) != 0) {
            throw new IllegalArgumentException("Line %d: %s + %s is not %d x %s at %s%%".formatted(lineNo, amount,
                    taxAmount, quantity, unitPrice, taxRate));
        }
        amount = expectedAmount;
        taxAmount = expectedTax;
    }

    /** A line of a case decided before P7a, or any other line: no decision named. */
    public EInvoiceLine(UUID id, int lineNo, Kind kind, FeeKind feeKind, UUID orderLineId, String sku,
                        String itemName, String unit, int quantity, Integer unitsPerCarton, BigDecimal unitPrice,
                        BigDecimal taxRate, BigDecimal amount, BigDecimal taxAmount, UUID deliveryFailureCaseId) {
        this(id, lineNo, kind, feeKind, orderLineId, sku, itemName, unit, quantity, unitsPerCarton, unitPrice, taxRate,
                amount, taxAmount, deliveryFailureCaseId, null);
    }

    /** Any line but a redelivery fee's: it names no delivery failure case. */
    public EInvoiceLine(UUID id, int lineNo, Kind kind, FeeKind feeKind, UUID orderLineId, String sku,
                        String itemName, String unit, int quantity, Integer unitsPerCarton, BigDecimal unitPrice,
                        BigDecimal taxRate, BigDecimal amount, BigDecimal taxAmount) {
        this(id, lineNo, kind, feeKind, orderLineId, sku, itemName, unit, quantity, unitsPerCarton, unitPrice, taxRate,
                amount, taxAmount, null, null);
    }

    /** Goods of one order line: {@code quantity} of {@code unit} at {@code unitPrice} each. */
    public static EInvoiceLine goods(UUID id, int lineNo, UUID orderLineId, String sku, String itemName, String unit,
                                     int quantity, Integer unitsPerCarton, BigDecimal unitPrice, BigDecimal taxRate) {
        BigDecimal price = unitPrice.setScale(0, RoundingMode.UNNECESSARY);
        BigDecimal amount = price.multiply(BigDecimal.valueOf(quantity));
        return new EInvoiceLine(id, lineNo, Kind.GOODS, null, orderLineId, sku, itemName, unit, quantity,
                unitsPerCarton, price, taxRate, amount, vat(amount, taxRate));
    }

    /** A fee, once, for {@code amount}. */
    public static EInvoiceLine fee(UUID id, int lineNo, FeeKind feeKind, String sku, String itemName, String unit,
                                   BigDecimal amount, BigDecimal taxRate) {
        BigDecimal price = amount.setScale(0, RoundingMode.UNNECESSARY);
        return new EInvoiceLine(id, lineNo, Kind.FEE, feeKind, null, sku, itemName, unit, 1, null, price, taxRate,
                price, vat(price, taxRate));
    }

    /**
     * The redelivery fee of delivery failure case {@code caseId}, once, for {@code amount} at the rate fixed on the case
     * (WF-05 redelivery spec PR 2, 21 BR-16).
     */
    public static EInvoiceLine redeliveryFee(UUID id, int lineNo, UUID caseId, String itemName, String unit,
                                             BigDecimal amount, BigDecimal taxRate) {
        return redeliveryFee(id, lineNo, caseId, null, itemName, unit, amount, taxRate);
    }

    /** P8: the redelivery fee of decision {@code decisionId} of GT case {@code caseId} (null: a D58 case's one fee). */
    public static EInvoiceLine redeliveryFee(UUID id, int lineNo, UUID caseId, UUID decisionId, String itemName,
                                             String unit, BigDecimal amount, BigDecimal taxRate) {
        BigDecimal price = amount.setScale(0, RoundingMode.UNNECESSARY);
        return new EInvoiceLine(id, lineNo, Kind.FEE, FeeKind.REDELIVERY_FEE, null, null, itemName, unit, 1, null,
                price, taxRate, price, vat(price, taxRate), Objects.requireNonNull(caseId, "caseId"), decisionId);
    }

    /** What makes a redelivery fee line once: its decision (GT), else its case (D58); null on any other line. */
    public UUID redeliveryKey() {
        return deliveryFailureDecisionId != null ? deliveryFailureDecisionId : deliveryFailureCaseId;
    }

    /** A line of no value that says what an adjustment corrects when no money changes. */
    public static EInvoiceLine note(UUID id, int lineNo, String text, String unit) {
        return new EInvoiceLine(id, lineNo, Kind.NOTE, null, null, null, text, unit, 1, null, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
    }

    /**
     * This line as a correction states it: the same goods or fee, with the quantity, price, rate and name given. On
     * an adjustment the quantity carries the direction - below zero reduces (TT 91 Điều 10 khoản 6 điểm c) - and the
     * price is what each unit changes by; on a replacement they are what the line should have said.
     */
    public EInvoiceLine corrected(UUID id, int lineNo, int quantity, Integer unitsPerCarton, String unit,
                                  BigDecimal unitPrice, BigDecimal taxRate, String name) {
        BigDecimal price = unitPrice.setScale(0, RoundingMode.UNNECESSARY);
        BigDecimal amount = price.multiply(BigDecimal.valueOf(quantity));
        return new EInvoiceLine(id, lineNo, kind, feeKind, orderLineId, sku, name, unit, quantity, unitsPerCarton,
                price, taxRate, amount, vat(amount, taxRate), deliveryFailureCaseId, deliveryFailureDecisionId);
    }

    /** The pieces this line counts: its cartons times the pieces in one, or its quantity when counted in pieces. */
    public long pieces() {
        return (long) quantity * (unitsPerCarton == null ? 1 : unitsPerCarton);
    }

    /** The same line under another name: the one thing the accountant corrects on a draft's line. */
    public EInvoiceLine renamed(String name) {
        return new EInvoiceLine(id, lineNo, kind, feeKind, orderLineId, sku, name, unit, quantity, unitsPerCarton,
                unitPrice, taxRate, amount, taxAmount, deliveryFailureCaseId, deliveryFailureDecisionId);
    }

    /** {@code amount} at {@code ratePercent}, rounded half up to the dong (away from zero below it, as the database rounds). */
    public static BigDecimal vat(BigDecimal amount, BigDecimal ratePercent) {
        return amount.multiply(ratePercent).divide(HUNDRED, 0, RoundingMode.HALF_UP);
    }
}
