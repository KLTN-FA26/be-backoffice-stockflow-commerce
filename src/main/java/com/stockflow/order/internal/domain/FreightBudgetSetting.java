package com.stockflow.order.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Optional;

/**
 * The two figures of the vehicle budget (HOP-DONG-API §1.4, §1.10, §3.2): the contingency a quote's budget adds to the
 * price of its vehicles (VC-4), and the threshold above a trip's budget at which a booking waits for the Sales Manager
 * (VC-12). Both are percentages from 0 to 100 with at most two decimals (O-21); a threshold of 0 means every price at or
 * above the budget needs approval.
 *
 * <p>The Sales Manager changes them and every change is logged (VC-14), so {@link #change} answers the fact to log - or
 * nothing when the values did not move, because a log of saves that changed nothing would bury the real changes. The
 * same bounds are {@code ck_freight_budget_setting_contingency} / {@code _threshold} in the table.</p>
 */
public record FreightBudgetSetting(BigDecimal contingencyPercent, BigDecimal overrunThresholdPercent) {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    /** A note longer than this is refused ({@code freight_budget_setting_change.note}). */
    public static final int NOTE_MAX = 500;

    public FreightBudgetSetting {
        contingencyPercent = percent("contingencyPercent", contingencyPercent);
        overrunThresholdPercent = percent("overrunThresholdPercent", overrunThresholdPercent);
    }

    /**
     * One change as the log keeps it.
     *
     * @param note why, trimmed; null when none was given
     */
    public record Change(FreightBudgetSetting before, FreightBudgetSetting after, String note) {
    }

    /**
     * The change to these values, or empty when they are the ones in force (compared as numbers: {@code 10} and
     * {@code 10.00} are the same percentage).
     *
     * @param note why, optional; blank counts as none
     * @throws BusinessException {@code VALIDATION_FAILED} with the field at fault: a value missing, outside 0..100 or
     *         with more than two decimals, or a note above {@value #NOTE_MAX} characters
     */
    public Optional<Change> change(BigDecimal contingency, BigDecimal threshold, String note) {
        FreightBudgetSetting after = new FreightBudgetSetting(contingency, threshold);
        String why = note == null || note.isBlank() ? null : note.strip();
        if (why != null && why.length() > NOTE_MAX) {
            throw invalid("note", "A note is at most " + NOTE_MAX + " characters", "Size",
                    "refusal.setting.noteTooLong", NOTE_MAX);
        }
        if (after.contingencyPercent.compareTo(contingencyPercent) == 0
                && after.overrunThresholdPercent.compareTo(overrunThresholdPercent) == 0) {
            return Optional.empty();
        }
        return Optional.of(new Change(this, after, why));
    }

    private static BigDecimal percent(String field, BigDecimal value) {
        if (value == null) {
            throw invalid(field, field + " is required", "NotNull", "refusal.setting.percentRequired", field);
        }
        if (value.signum() < 0 || value.compareTo(HUNDRED) > 0) {
            throw invalid(field, field + " is a percentage from 0 to 100", "Range", "refusal.setting.percentRange",
                    field);
        }
        if (value.stripTrailingZeros().scale() > 2) {
            throw invalid(field, field + " has at most two decimals", "Digits", "refusal.setting.percentDigits",
                    field);
        }
        return value.setScale(2, RoundingMode.UNNECESSARY);
    }

    /** A 400 on {@code field}, read by people in their own language from {@code key}; {@code message} for the log. */
    private static BusinessException invalid(String field, String message, String code, String key,
                                              Object... arguments) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                List.of(FieldError.localized(field, message, code, key, arguments))).localized(key, arguments);
    }
}
