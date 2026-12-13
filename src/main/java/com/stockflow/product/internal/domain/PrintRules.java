package com.stockflow.product.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The checks the print configuration's aggregates share, each the Java twin of a CHECK of V20270410000100, and the one
 * shape of their refusal: {@code PRINT_RULE_INVALID} naming the request field and the rule's code, as
 * {@link PrintConfigRules#invalid} does for a template, so the admin screen puts the reason next to the input.
 */
public final class PrintRules {

    /** {@code ck_print_methods_code}, {@code ck_print_product_types_code}: a technical code, never changed. */
    static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]{1,31}");
    /** The colours a design may use, any tier: {@code BETWEEN 1 AND 12}. */
    static final int MIN_COLOURS = 1;
    static final int MAX_COLOURS = 12;
    /** The largest size a geometry field takes: a print area is at most 2000 mm (PrintConfigRules). */
    static final BigDecimal MAX_MM = BigDecimal.valueOf(2000);

    private PrintRules() {
    }

    /** {@code PRINT_RULE_INVALID} for {@code reason}, naming {@code field} and the rule broken. */
    public static BusinessException invalid(String field, String rule, String reason) {
        return new BusinessException(ErrorCode.PRINT_RULE_INVALID, reason,
                List.of(new FieldError(field, reason, rule)));
    }

    /** The same for a rule about several fields at once. */
    static BusinessException invalidTogether(String rule, String reason, String... fields) {
        return new BusinessException(ErrorCode.PRINT_RULE_INVALID, reason,
                Arrays.stream(fields).map(field -> new FieldError(field, reason, rule)).toList());
    }

    /** A code as the CHECK takes it; nothing is trimmed or upper-cased behind the caller's back. */
    static String requireCode(String code, String field) {
        if (code == null || !CODE.matcher(code).matches()) {
            throw invalid(field, "Pattern",
                    "A code is 2 to 32 characters: a capital letter, then capitals, digits or underscores");
        }
        return code;
    }

    /** {@code btrim(x) <> '' AND x = btrim(x)} and the column's length. */
    static String requireText(String text, String field, int maxLength) {
        if (text == null || text.isBlank()) {
            throw invalid(field, "NotBlank", "The " + field + " cannot be empty");
        }
        if (!text.equals(text.strip())) {
            throw invalid(field, "Trimmed", "The " + field + " cannot start or end with a space");
        }
        if (text.length() > maxLength) {
            throw invalid(field, "Size", "The " + field + " is at most " + maxLength + " characters");
        }
        return text;
    }

    /** A text that may be absent: absent, or as {@link #requireText}. */
    static String optionalText(String text, String field, int maxLength) {
        return text == null ? null : requireText(text, field, maxLength);
    }

    static Integer requireColours(Integer colours, String field) {
        if (colours != null && (colours < MIN_COLOURS || colours > MAX_COLOURS)) {
            throw invalid(field, "Range", "The number of colours is between 1 and 12");
        }
        return colours;
    }

    /**
     * A size in millimetres or points as {@code numeric(n,2)} keeps it: at most two decimals (never rounded silently -
     * the rule's fingerprint hashes the stored value) and within {@code [0 or above 0, max]}.
     */
    static BigDecimal requireSize(BigDecimal value, String field, boolean zeroAllowed, BigDecimal max) {
        if (value == null) {
            return null;
        }
        if (value.stripTrailingZeros().scale() > 2) {
            throw invalid(field, "Digits", "The " + field + " has at most two decimals");
        }
        int sign = value.signum();
        if (sign < 0 || (sign == 0 && !zeroAllowed) || value.compareTo(max) > 0) {
            throw invalid(field, "Range", "The " + field + " must be " + (zeroAllowed ? "0" : "more than 0")
                    + " to " + max.toPlainString());
        }
        return value.setScale(2);
    }
}
