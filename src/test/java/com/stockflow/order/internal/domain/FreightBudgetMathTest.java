package com.stockflow.order.internal.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** HOP-DONG-API §1.4 - §1.6 and the worked example of §1.13. */
class FreightBudgetMathTest {

    private static BigDecimal d(String value) {
        return new BigDecimal(value);
    }

    /** §1.13: A 300 cartons of 50x40x40 cm (0.08 m³), B 100 of 60x40x50 (0.12 m³); two trucks at 1 500 000 excl. VAT. */
    private static final List<FreightBudgetMath.LineInput> EXAMPLE = List.of(
            new FreightBudgetMath.LineInput("A", 300, d("50").multiply(d("40")).multiply(d("40")).movePointLeft(6)),
            new FreightBudgetMath.LineInput("B", 100, d("60").multiply(d("40")).multiply(d("50")).movePointLeft(6)));

    @Test
    @DisplayName("§1.13: B = 3 300 000; b_A = 7 333.3333, s_A = 7 334 (rounded up); b_B = s_B = 11 000; suggested "
            + "3 300 200 (+200 of rounding)")
    void theWorkedExample() {
        // Ahamove for TRUCK_5T: total 1 620 000 with VAT 120 000 -> 1 500 000 a truck, one truck per batch.
        BigDecimal unit = d("1620000").subtract(d("120000"));
        BigDecimal cost = unit.multiply(BigDecimal.ONE).add(unit.multiply(BigDecimal.ONE));
        FreightBudgetMath.Result result = FreightBudgetMath.of(cost, d("10.00"), EXAMPLE);

        assertThat(result.estimatedCost()).isEqualByComparingTo("3000000");
        assertThat(result.budget()).isEqualByComparingTo("3300000");
        assertThat(result.budget().scale()).isZero();
        assertThat(result.totalVolumeM3()).isEqualByComparingTo("36");
        FreightBudgetMath.LineBudget a = result.lines().get(0);
        FreightBudgetMath.LineBudget b = result.lines().get(1);
        assertThat(a.budgetPerCarton()).isEqualTo(d("7333.3333"));
        assertThat(a.suggestedSurchargePerCarton()).isEqualTo(d("7334"));
        assertThat(a.budgetShare()).isEqualByComparingTo("2200000");
        assertThat(b.budgetPerCarton()).isEqualByComparingTo("11000");
        assertThat(b.suggestedSurchargePerCarton()).isEqualByComparingTo("11000");
        assertThat(result.suggestedFee()).isEqualByComparingTo("3300200");
        assertThat(result.suggestedDifference()).isEqualByComparingTo("200");

        // Sales lower B's surcharge to 10 000: F = 3 200 200, D = -99 800, D% = -3.02.
        BigDecimal fee = FreightBudgetMath.fee(List.of(new FreightBudgetMath.Surcharge(300, d("7334")),
                new FreightBudgetMath.Surcharge(100, d("10000"))));
        assertThat(fee).isEqualByComparingTo("3200200");
        assertThat(FreightBudgetMath.difference(fee, result.budget())).isEqualByComparingTo("-99800");
        assertThat(FreightBudgetMath.differencePercent(fee, result.budget())).isEqualTo(d("-3.02"));
    }

    @Test
    @DisplayName("the budget is rounded once, half up, and the suggestion always up")
    void rounding() {
        assertThat(FreightBudgetMath.budget(d("1000.4999"), d("0"))).isEqualByComparingTo("1000");
        assertThat(FreightBudgetMath.budget(d("1000.5"), d("0"))).isEqualByComparingTo("1001");
        assertThat(FreightBudgetMath.budget(d("999"), d("12.5"))).as("1 123.875").isEqualByComparingTo("1124");
        // 1000 over three equal cartons: 333.3333 each, suggested 334 - never short of the budget.
        FreightBudgetMath.Result result = FreightBudgetMath.of(d("1000"), d("0"), List.of(
                new FreightBudgetMath.LineInput("A", 3, d("0.1"))));
        assertThat(result.lines().getFirst().budgetPerCarton()).isEqualTo(d("333.3333"));
        assertThat(result.lines().getFirst().suggestedSurchargePerCarton()).isEqualByComparingTo("334");
        assertThat(result.suggestedDifference()).isEqualByComparingTo("2");
    }

    @Test
    @DisplayName("no budget (nothing priced): no figure per line and no suggestion")
    void nullBudget() {
        FreightBudgetMath.Result result = FreightBudgetMath.of(null, d("10"), EXAMPLE);
        assertThat(result.budget()).isNull();
        assertThat(result.suggestedFee()).isNull();
        assertThat(result.suggestedDifference()).isNull();
        assertThat(result.lines()).allSatisfy(line -> {
            assertThat(line.budgetPerCarton()).isNull();
            assertThat(line.suggestedSurchargePerCarton()).isNull();
            assertThat(line.estimable()).isTrue();
        });
        assertThat(FreightBudgetMath.difference(d("5"), null)).isNull();
        assertThat(FreightBudgetMath.differencePercent(d("5"), null)).isNull();
        assertThat(FreightBudgetMath.differencePercent(d("5"), BigDecimal.ZERO)).as("zero budget").isNull();
    }

    @Test
    @DisplayName("a line that cannot be measured is out of the volume and has no share (Sales type its surcharge); the "
            + "others share the whole budget and the suggested fee sums them (review fix 2026-12-01, §1.5)")
    void anUnmeasuredLine() {
        FreightBudgetMath.Result result = FreightBudgetMath.of(d("3000000"), d("10"), List.of(EXAMPLE.get(0),
                EXAMPLE.get(1), new FreightBudgetMath.LineInput("C", 50, null)));
        assertThat(result.totalVolumeM3()).isEqualByComparingTo("36");
        FreightBudgetMath.LineBudget c = result.lines().get(2);
        assertThat(c.estimable()).isFalse();
        assertThat(c.volumeM3()).isNull();
        assertThat(c.budgetPerCarton()).isNull();
        assertThat(c.suggestedSurchargePerCarton()).isNull();
        assertThat(result.lines().get(0).budgetPerCarton()).isEqualTo(d("7333.3333"));
        assertThat(result.suggestedFee()).as("7 334 x 300 + 11 000 x 100, line C left out")
                .isEqualByComparingTo("3300200");
        assertThat(result.suggestedDifference()).isEqualByComparingTo("200");
    }

    @Test
    @DisplayName("zero volume guard: with no line measured the budget is shared with nobody")
    void zeroVolume() {
        FreightBudgetMath.Result result = FreightBudgetMath.of(d("0"), d("10"), List.of(
                new FreightBudgetMath.LineInput("C", 5, null)));
        assertThat(result.budget()).isEqualByComparingTo("0");
        assertThat(result.totalVolumeM3()).isEqualByComparingTo("0");
        assertThat(result.lines().getFirst().budgetPerCarton()).isNull();
        assertThat(result.suggestedFee()).isNull();
    }

    @Test
    @DisplayName("the fee counts only the surcharges set, whole VND; 0 for none")
    void theFee() {
        assertThat(FreightBudgetMath.fee(List.of(new FreightBudgetMath.Surcharge(10, null)))).isEqualByComparingTo("0");
        assertThat(FreightBudgetMath.fee(List.of(new FreightBudgetMath.Surcharge(10, d("1500.0000")),
                new FreightBudgetMath.Surcharge(3, null))).scale()).isZero();
    }
}
