package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Money;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.Objects;

/**
 * A price break: from {@code minQuantity} cartons up (units on a line drafted before 4B-2), {@code unitPrice} per
 * piece (kltn-docs 14 BR-07, BR-08). Whole VND, positive
 * ({@code ck_quote_price_tier_price}), because order lines are VND and a fraction of a dong cannot be
 * invoiced.
 *
 * <p>{@code band} is the price band the break was sent with ({@link BandSnapshot}, B2.3): null on a draft, on a KEEP
 * line of a supplement and on a line drafted before 4B-2; set by the send, cleared when the quote is a draft again.</p>
 */
public record PriceTier(int minQuantity, Money unitPrice, BandSnapshot band) {

    /** A break with no band taken: every break of a draft. */
    public PriceTier(int minQuantity, Money unitPrice) {
        this(minQuantity, unitPrice, null);
    }

    /**
     * From an amount as entered. Checked here, before {@link Money}: Money keeps VND at whole dong by
     * rounding, which would turn 2,500.50 into 2,501 without a word.
     */
    public static PriceTier of(int minQuantity, java.math.BigDecimal unitPrice) {
        if (unitPrice == null || unitPrice.signum() <= 0 || unitPrice.stripTrailingZeros().scale() > 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A quoted unit price is a positive whole VND amount")
                    .localized("refusal.quote.unitPrice");
        }
        return new PriceTier(minQuantity, new Money(unitPrice, Money.VND));
    }

    public PriceTier {
        Objects.requireNonNull(unitPrice, "unitPrice");
        if (minQuantity < 1) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A price tier starts at 1 unit or more")
                    .localized("refusal.quote.tierStart");
        }
        if (!Money.VND.equals(unitPrice.currency()) || unitPrice.amount().signum() <= 0
                || unitPrice.amount().stripTrailingZeros().scale() > 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A quoted unit price is a positive whole VND amount")
                    .localized("refusal.quote.unitPrice");
        }
    }

    /** This break with the band it is sent with. */
    public PriceTier withBand(BandSnapshot snapshot) {
        return new PriceTier(minQuantity, unitPrice, Objects.requireNonNull(snapshot, "snapshot"));
    }

    /** This break with no band: the quote is a draft again. */
    public PriceTier withoutBand() {
        return band == null ? this : new PriceTier(minQuantity, unitPrice, null);
    }
}
