package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * A surcharge per carton on a carton line, with the reason the customer reads (pricing plan 2026-12-03 section 4; owner
 * decision Q5): double packing against damp, a label the customer asked for. No approval - it only raises what the
 * customer pays. The money is the {@code CARTON_SURCHARGE} fee line of the SKU, {@code perCarton x cartons}, at the
 * goods line's VAT (Luat 48/2024/QH15 art. 7.2: a surcharge is part of the goods' taxable price).
 *
 * <p>{@code ck_quote_line_carton_surcharge} and {@code ck_order_line_carton_surcharge} say it again.</p>
 *
 * @param perCarton whole VND, 1 to {@link #MAX_PER_CARTON}
 * @param reason    1 to {@link #MAX_REASON} characters, stripped
 */
public record CartonSurcharge(BigDecimal perCarton, String reason) {

    /** As much as the shipping surcharge allows a carton (O-21). */
    public static final BigDecimal MAX_PER_CARTON = BigDecimal.valueOf(10_000_000);
    public static final int MAX_REASON = 200;

    public CartonSurcharge {
        Objects.requireNonNull(perCarton, "perCarton");
        if (perCarton.signum() <= 0 || perCarton.compareTo(MAX_PER_CARTON) > 0
                || perCarton.stripTrailingZeros().scale() > 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A surcharge per carton is whole VND from 1 to "
                    + MAX_PER_CARTON.toPlainString()).localized("refusal.quote.cartonSurchargeAmount",
                    MAX_PER_CARTON.toPlainString());
        }
        String stripped = reason == null ? "" : reason.strip();
        if (stripped.isEmpty() || stripped.length() > MAX_REASON) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A surcharge per carton says why, in 1 to "
                    + MAX_REASON + " characters").localized("refusal.quote.cartonSurchargeReason", MAX_REASON);
        }
        perCarton = perCarton.setScale(0, java.math.RoundingMode.UNNECESSARY);
        reason = stripped;
    }

    /**
     * Both or neither: an amount without a reason, or a reason without an amount, is refused; neither is no surcharge.
     *
     * @return null when neither is given
     */
    public static CartonSurcharge ofNullable(BigDecimal perCarton, String reason) {
        boolean noReason = reason == null || reason.isBlank();
        if (perCarton == null && noReason) {
            return null;
        }
        if (perCarton == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A surcharge reason goes with its amount per carton")
                    .localized("refusal.quote.cartonSurchargeAmount", MAX_PER_CARTON.toPlainString());
        }
        return new CartonSurcharge(perCarton, reason);
    }

    /** The surcharge of {@code cartons} cartons. */
    public BigDecimal of(int cartons) {
        return perCarton.multiply(BigDecimal.valueOf(cartons));
    }

    public static BigDecimal perCartonOf(CartonSurcharge surcharge) {
        return surcharge == null ? null : surcharge.perCarton();
    }

    public static String reasonOf(CartonSurcharge surcharge) {
        return surcharge == null ? null : surcharge.reason();
    }
}
