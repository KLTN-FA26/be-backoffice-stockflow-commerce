package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The vehicle budget parameters (VC-4, VC-12, VC-14; O-21): bounds, two decimals, and a change only when one moves. */
class FreightBudgetSettingTest {

    private static final FreightBudgetSetting DEFAULTS = new FreightBudgetSetting(new BigDecimal("10"),
            new BigDecimal("10.00"));

    @Test
    @DisplayName("O-21: 0 and 100 are allowed, with two decimals; values are kept at scale 2")
    void boundsAndScale() {
        FreightBudgetSetting edges = new FreightBudgetSetting(BigDecimal.ZERO, new BigDecimal("100"));
        assertThat(edges.contingencyPercent()).isEqualByComparingTo("0").hasToString("0.00");
        assertThat(edges.overrunThresholdPercent()).hasToString("100.00");
        assertThat(new FreightBudgetSetting(new BigDecimal("12.50"), new BigDecimal("99.990")).overrunThresholdPercent())
                .hasToString("99.99");
    }

    @Test
    @DisplayName("O-21: below 0, above 100, three decimals or missing are VALIDATION_FAILED naming the field")
    void outOfBounds() {
        assertInvalid(() -> new FreightBudgetSetting(new BigDecimal("-0.01"), BigDecimal.TEN), "contingencyPercent");
        assertInvalid(() -> new FreightBudgetSetting(new BigDecimal("100.01"), BigDecimal.TEN), "contingencyPercent");
        assertInvalid(() -> new FreightBudgetSetting(BigDecimal.TEN, new BigDecimal("101")), "overrunThresholdPercent");
        assertInvalid(() -> new FreightBudgetSetting(BigDecimal.TEN, new BigDecimal("10.125")),
                "overrunThresholdPercent");
        assertInvalid(() -> new FreightBudgetSetting(null, BigDecimal.TEN), "contingencyPercent");
        assertInvalid(() -> DEFAULTS.change(BigDecimal.TEN, null, null), "overrunThresholdPercent");
    }

    @Test
    @DisplayName("VC-14: a change moving a value is the fact to log, before and after, with the note trimmed")
    void aChangeIsLogged() {
        Optional<FreightBudgetSetting.Change> change = DEFAULTS.change(new BigDecimal("12.5"), BigDecimal.TEN,
                "  Ahamove raised prices ");
        assertThat(change).isPresent();
        assertThat(change.get().before()).isEqualTo(DEFAULTS);
        assertThat(change.get().after().contingencyPercent()).hasToString("12.50");
        assertThat(change.get().after().overrunThresholdPercent()).hasToString("10.00");
        assertThat(change.get().note()).isEqualTo("Ahamove raised prices");
        assertThat(DEFAULTS.change(BigDecimal.TEN, BigDecimal.ZERO, "   ")).get()
                .extracting(FreightBudgetSetting.Change::note).isNull();
    }

    @Test
    @DisplayName("VC-14: the same values, however written, change nothing and log nothing")
    void noOpChange() {
        assertThat(DEFAULTS.change(new BigDecimal("10.0"), new BigDecimal("10"), "nothing")).isEmpty();
    }

    @Test
    @DisplayName("A note longer than the log keeps is refused")
    void noteTooLong() {
        assertInvalid(() -> DEFAULTS.change(BigDecimal.ONE, BigDecimal.TEN, "x".repeat(501)), "note");
        assertThat(DEFAULTS.change(BigDecimal.ONE, BigDecimal.TEN, "x".repeat(500))).isPresent();
    }

    private static void assertInvalid(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String field) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(e.fieldErrors()).extracting(com.stockflow.common.api.FieldError::field).containsExactly(field);
        });
    }
}
