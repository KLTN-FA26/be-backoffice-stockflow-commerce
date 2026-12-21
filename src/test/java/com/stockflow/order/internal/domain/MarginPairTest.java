package com.stockflow.order.internal.domain;

import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static com.stockflow.order.internal.domain.CostSheetTest.refused;
import static org.assertj.core.api.Assertions.assertThat;

/** A markup pair (ADR-0021; BR-Q05): 0 <= min <= target <= 1000, two decimals at most. */
class MarginPairTest {

    @Test
    @DisplayName("Within the bounds, equal allowed, kept to two decimals")
    void accepted() {
        assertThat(MarginPair.of("10", "30").minPercent()).isEqualTo(new BigDecimal("10.00"));
        assertThat(MarginPair.of("0", "0").targetPercent()).isEqualByComparingTo("0");
        assertThat(MarginPair.of("25.5", "25.50").minPercent()).isEqualByComparingTo("25.5");
        assertThat(MarginPair.of("12.25", "1000").targetPercent()).isEqualByComparingTo("1000");
        assertThat(MarginPair.of("10", "30").sameAs(MarginPair.of("10.00", "30.0"))).isTrue();
        assertThat(MarginPair.of("10", "30").sameAs(MarginPair.of("10", "31"))).isFalse();
    }

    @Test
    @DisplayName("Refused: negative, above 1000, min above target, three decimals, missing")
    void refusedPairs() {
        refused(() -> MarginPair.of("-1", "30"), ErrorCode.MARGIN_POLICY_INVALID, "minMarkupPercent");
        refused(() -> MarginPair.of("10", "1000.01"), ErrorCode.MARGIN_POLICY_INVALID, "targetMarkupPercent");
        refused(() -> MarginPair.of("31", "30"), ErrorCode.MARGIN_POLICY_INVALID, "minMarkupPercent");
        refused(() -> MarginPair.of("10.125", "30"), ErrorCode.MARGIN_POLICY_INVALID, "minMarkupPercent");
        refused(() -> new MarginPair(null, BigDecimal.TEN), ErrorCode.MARGIN_POLICY_INVALID, "minMarkupPercent");
        refused(() -> new MarginPair(BigDecimal.ONE, null), ErrorCode.MARGIN_POLICY_INVALID, "targetMarkupPercent");
    }
}
