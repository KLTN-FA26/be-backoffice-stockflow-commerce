package com.stockflow.order.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.List;

/**
 * The refusals of the cost and margin rules (ADR-0021), each naming the request field at fault: the error code says
 * what kind of rule failed and is translated by its bundle entry; the field tells the screen where to point.
 */
final class PricingRefusals {

    /** A note or reason longer than this is refused: every column that keeps one is {@code varchar(500)}. */
    static final int TEXT_MAX = 500;

    private PricingRefusals() {
    }

    static BusinessException refused(ErrorCode code, String field, String message) {
        return new BusinessException(code, message, List.of(new FieldError(field, message, code.name())));
    }

    /** The text trimmed, null for none or blank; refused above {@value #TEXT_MAX} characters as {@code code}. */
    static String text(ErrorCode code, String field, String text) {
        String trimmed = text == null || text.isBlank() ? null : text.strip();
        if (trimmed != null && trimmed.length() > TEXT_MAX) {
            throw refused(code, field, field + " is at most " + TEXT_MAX + " characters");
        }
        return trimmed;
    }
}
