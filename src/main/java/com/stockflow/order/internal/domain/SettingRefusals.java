package com.stockflow.order.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.util.List;

/**
 * The 400 a pricing setting answers for a value out of its bounds (pricing plan 2026-12-03): one field at fault, read by
 * people in their own language from a bundle key, with the English message for the log. Shared by the threshold, the
 * shipping fee policy and the default plate fees, so the three screens refuse alike.
 */
final class SettingRefusals {

    /** A note longer than this is refused; every change log of these settings keeps at most this much. */
    static final int NOTE_MAX = 500;

    private SettingRefusals() {
    }

    static BusinessException invalid(String field, String message, String code, String key, Object... arguments) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                List.of(FieldError.localized(field, message, code, key, arguments))).localized(key, arguments);
    }

    /** The note trimmed, null for none or blank; refused above {@value #NOTE_MAX} characters. */
    static String note(String note) {
        String why = note == null || note.isBlank() ? null : note.strip();
        if (why != null && why.length() > NOTE_MAX) {
            throw invalid("note", "A note is at most " + NOTE_MAX + " characters", "Size",
                    "refusal.setting.noteTooLong", NOTE_MAX);
        }
        return why;
    }

    /** A whole number of VND, 0 or more, at scale 0; {@code field} names it in the refusal. */
    static BigDecimal wholeDong(String field, BigDecimal value) {
        if (value == null || value.signum() < 0 || value.stripTrailingZeros().scale() > 0) {
            throw invalid(field, field + " is a whole number of dong, 0 or more", "Amount",
                    "refusal.pricing.wholeDong", field);
        }
        return value.setScale(0, java.math.RoundingMode.UNNECESSARY);
    }
}
