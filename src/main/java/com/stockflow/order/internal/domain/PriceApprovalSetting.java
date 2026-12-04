package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;

/**
 * The price-approval threshold as the Sales Manager keeps it (kltn-docs 14 BR-10, D40; pricing plan 2026-12-03 Q6): a
 * percentage in [0, 100) with at most two decimals. 100 is refused because a price of 0 would then pass the check
 * ({@link QuotePriceCheck} refuses it as well). The same bounds are {@code ck_price_approval_setting_threshold}.
 *
 * <p>{@link #change} answers the fact to log (who, when, from, to are the service's), or nothing when the value did
 * not move: a log of saves that changed nothing would bury the real changes (as {@link FreightBudgetSetting}).</p>
 */
public record PriceApprovalSetting(BigDecimal thresholdPercent) {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    public PriceApprovalSetting {
        thresholdPercent = threshold(thresholdPercent);
    }

    /** One change as the log keeps it; {@code note} trimmed, null when none was given. */
    public record Change(PriceApprovalSetting before, PriceApprovalSetting after, String note) {
    }

    /**
     * The change to this threshold, or empty when it is the one in force (compared as numbers: 10 and 10.00 are equal).
     *
     * @throws com.stockflow.common.error.BusinessException {@code VALIDATION_FAILED}: missing, outside [0, 100), more
     *         than two decimals, or a note above 500 characters
     */
    public Optional<Change> change(BigDecimal threshold, String note) {
        PriceApprovalSetting after = new PriceApprovalSetting(threshold);
        String why = SettingRefusals.note(note);
        if (after.thresholdPercent.compareTo(thresholdPercent) == 0) {
            return Optional.empty();
        }
        return Optional.of(new Change(this, after, why));
    }

    /**
     * The lowest price per piece, in whole dong, that passes against {@code reference} at this threshold: a price below
     * it waits for approval. {@code ceil(reference x (100 - threshold) / 100)}, because a price is whole dong and
     * "more than threshold below" is strict - so a price exactly at the floor passes, and one dong under it does not.
     */
    public BigDecimal floorOf(BigDecimal reference) {
        return reference.multiply(HUNDRED.subtract(thresholdPercent))
                .divide(HUNDRED, 0, RoundingMode.CEILING);
    }

    private static BigDecimal threshold(BigDecimal value) {
        String field = "thresholdPercent";
        if (value == null) {
            throw SettingRefusals.invalid(field, field + " is required", "NotNull", "refusal.setting.percentRequired",
                    field);
        }
        if (value.signum() < 0 || value.compareTo(HUNDRED) >= 0) {
            throw SettingRefusals.invalid(field, field + " is a percentage from 0 up to, not including, 100", "Range",
                    "refusal.setting.thresholdRange", field);
        }
        if (value.stripTrailingZeros().scale() > 2) {
            throw SettingRefusals.invalid(field, field + " has at most two decimals", "Digits",
                    "refusal.setting.percentDigits", field);
        }
        return value.setScale(2, RoundingMode.UNNECESSARY);
    }
}
