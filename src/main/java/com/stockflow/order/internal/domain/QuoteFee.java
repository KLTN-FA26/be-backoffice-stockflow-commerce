package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.FeeKind;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * A fee line of a quote (kltn-docs 14 BR-09, BR-17, BR-20, BR-21; team plan 4B-3): the plate fee of a SKU on the quote
 * produced for the first time - the system adds it, Sales enters its amount - or the shipping fee Sales adds and prices.
 * No cartons: it counts towards no MOQ or tier. Its VAT rate comes with it: the SKU's product tax class for a plate fee,
 * STANDARD for the shipping fee (D31).
 *
 * @param sku     the SKU a plate fee is for; null on the shipping fee
 * @param amount  whole VND; null for a plate fee whose amount Sales has not entered yet - the quote is not sent so
 * @param taxRate null while the SKU's product has no tax class - the quote is not sent so
 * @param plate   B2.5 (THIET-KE c.13): the plate set a plate fee is charged for, with its cause and cost, taken when the
 *                quote is sent and kept as sent; null on a draft, on any other fee, and on a fee sent before the rule
 */
public record QuoteFee(UUID id, FeeKind kind, Sku sku, Money amount, String taxClass, BigDecimal taxRate,
                       PlateCharge plate) {

    /**
     * B2.5: what a plate fee is charged for when the quote is sent - the set, why it is made, and its cost, which is
     * the fee's floor ({@code quote_fee_line.plate_floor}, no markup: KE-HOACH 3.11.5). Below it the fee waits for the
     * Sales Manager, as a price below its floor does.
     */
    public record PlateCharge(UUID setId, PlateSetCause cause, BigDecimal cost) {

        public PlateCharge {
            Objects.requireNonNull(setId, "setId");
            Objects.requireNonNull(cause, "cause");
            Objects.requireNonNull(cost, "cost");
            if (cost.signum() < 0) {
                throw new IllegalArgumentException("A plate set's cost is never below 0");
            }
        }

        /** The floor of the fee: the set's cost. */
        public BigDecimal floor() {
            return cost;
        }

        /** Where {@code amount} stands against the floor: at or above it, or below it ({@code ck_quote_fee_line_plate}). */
        public PriceZone zone(BigDecimal amount) {
            return amount.compareTo(cost) < 0 ? PriceZone.BELOW_FLOOR : PriceZone.AT_OR_ABOVE_SUGGESTED;
        }
    }

    /** A fee with no plate charge taken. */
    public QuoteFee(UUID id, FeeKind kind, Sku sku, Money amount, String taxClass, BigDecimal taxRate) {
        this(id, kind, sku, amount, taxClass, taxRate, null);
    }

    public QuoteFee {
        if (plate != null && (kind != FeeKind.PLATE_FEE || amount == null)) {
            throw new IllegalArgumentException("Only a priced plate fee is charged for a plate set");
        }
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(kind, "kind");
        if (kind.namesSku() != (sku != null)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "A plate fee names the SKU it is for; the shipping fee names none")
                    .localized("refusal.quote.feeSku");
        }
        // Pricing plan section 4: a carton surcharge is derived from its line - always an amount, above 0.
        if (kind == FeeKind.CARTON_SURCHARGE && (amount == null || amount.amount().signum() <= 0
                || amount.amount().stripTrailingZeros().scale() > 0)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A carton surcharge is a positive whole VND amount")
                    .localized("refusal.quote.cartonSurchargeAmount", CartonSurcharge.MAX_PER_CARTON.toPlainString());
        }
        if (amount != null && (!Money.VND.equals(amount.currency()) || amount.isNegative()
                || amount.amount().stripTrailingZeros().scale() > 0
                || (kind == FeeKind.SHIPPING_FEE && amount.isZero()))) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, kind == FeeKind.SHIPPING_FEE
                    ? "A shipping fee is a positive whole VND amount" : "A plate fee is a whole VND amount, 0 or more")
                    .localized(kind == FeeKind.SHIPPING_FEE ? "refusal.quote.shippingFeeAmount"
                            : "refusal.quote.plateFeeAmount");
        }
        if (kind == FeeKind.SHIPPING_FEE && amount == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A shipping fee is added with its amount")
                    .localized("refusal.quote.shippingFeeAmount");
        }
        if ((taxClass == null) != (taxRate == null)) {
            throw new IllegalArgumentException("A fee has its tax class and rate, or neither");
        }
        taxRate = taxRate == null ? null : Vat.rate(taxRate);
    }

    /** The same fee charged for {@code charge} (null: none taken - a draft again). */
    public QuoteFee withPlate(PlateCharge charge) {
        return new QuoteFee(id, kind, sku, amount, taxClass, taxRate, charge);
    }

    /** Below its floor: waits for the Sales Manager's approval (B2.5). False with no plate charge taken. */
    public boolean belowPlateFloor() {
        return plate != null && plate.zone(amount.amount()) == PriceZone.BELOW_FLOOR;
    }

    /** Whether Sales entered its amount. */
    public boolean priced() {
        return amount != null;
    }

    /** Its VAT; null until it has both its amount and its rate. */
    public Money tax() {
        return amount == null || taxRate == null ? null : Vat.of(amount, taxRate);
    }
}
