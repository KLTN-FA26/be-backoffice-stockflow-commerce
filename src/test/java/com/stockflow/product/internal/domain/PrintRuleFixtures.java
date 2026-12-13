package com.stockflow.product.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.assertj.core.api.ThrowableAssert;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The print configuration's starting rows (V20270410000200) as values, and the shape of a print-rule refusal. */
final class PrintRuleFixtures {

    private PrintRuleFixtures() {
    }

    static BigDecimal mm(String value) {
        return new BigDecimal(value);
    }

    /** SCREEN of the seed: spot, 3 colours, white ink that counts and underlays. */
    static PrintMethodSpec screen() {
        return spec(PrintInkMode.SPOT, 3, true, true, true);
    }

    static PrintMethodSpec spec(PrintInkMode inkMode, int maxColours, boolean whiteInk, boolean whiteCounts,
                                boolean whiteUnderbase) {
        return new PrintMethodSpec("In lụa", inkMode, maxColours, whiteInk, whiteCounts, whiteUnderbase,
                PrintToneMode.SOLID, mm("0.35"), mm("8"), mm("0.50"), mm("10"), true, OverLimitPolicy.BLOCK,
                TaperedCupArtwork.FLAT_DEVELOPED, null, 10);
    }

    /** A cup on one or two sides: a 60 mm frame, 3 mm margins, no bleed. */
    static PrintCellValues framed(String frameWidth) {
        return new PrintCellValues(null, frameWidth == null ? null : mm(frameWidth), null, null, null, mm("3"),
                mm("3"), mm("3"), mm("0"));
    }

    static PrintCellValues seamed(SeamMode mode, String gap) {
        return new PrintCellValues(null, null, null, mode, gap == null ? null : mm(gap), mm("3"), mm("3"), mm("3"),
                mm("3"));
    }

    /** A bag: no frame, no seam, no margin, 3 mm bleed. */
    static PrintCellValues flat() {
        return new PrintCellValues(null, null, null, null, null, mm("0"), mm("0"), mm("0"), mm("3"));
    }

    static void refusedAt(ThrowableAssert.ThrowingCallable call, String... fields) {
        assertThatThrownBy(call)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException refusal = (BusinessException) ex;
                    assertThat(refusal.errorCode()).isEqualTo(ErrorCode.PRINT_RULE_INVALID);
                    assertThat(refusal.fieldErrors()).extracting(FieldError::field).containsExactly(fields);
                    assertThat(refusal.fieldErrors()).allSatisfy(error -> assertThat(error.code()).isNotBlank());
                });
    }
}
