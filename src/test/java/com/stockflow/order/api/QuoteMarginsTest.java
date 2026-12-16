package com.stockflow.order.api;

import com.stockflow.order.api.QuoteMargins.Figures;
import com.stockflow.order.api.QuoteMargins.Line;
import com.stockflow.order.api.QuoteMargins.Tier;
import com.stockflow.order.api.QuoteMargins.Zone;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The one rounding rule of the margin report (on cost, QUYET-DINH-16-12 C2) and how lines add up, by hand. */
class QuoteMarginsTest {

    private static BigDecimal d(String value) {
        return new BigDecimal(value);
    }

    private static Tier tier(String price, String cost, String floor, String min) {
        return new Tier(1, d(price), d(cost), d(floor), d(floor), d(min), d(min), "SKU", Zone.DISCRETION, true, null);
    }

    @Test
    @DisplayName("Margin percent = margin x 100 / cost, two decimals, half up; absent for a cost of 0 or none")
    void onCost() {
        assertThat(QuoteMargins.onCost(d("3000"), d("30000"))).isEqualByComparingTo("10.00");
        assertThat(QuoteMargins.onCost(d("24000"), d("60000"))).isEqualByComparingTo("40.00");
        assertThat(QuoteMargins.onCost(d("24600"), d("114000"))).isEqualByComparingTo("21.58");
        assertThat(QuoteMargins.onCost(d("1"), d("32"))).as("3.125 half up").isEqualByComparingTo("3.13");
        assertThat(QuoteMargins.onCost(d("-1"), d("32"))).as("-3.125 half up, away from 0")
                .isEqualByComparingTo("-3.13");
        assertThat(QuoteMargins.onCost(d("-2400"), d("24000"))).isEqualByComparingTo("-10.00");
        assertThat(QuoteMargins.onCost(d("5"), BigDecimal.ZERO)).isNull();
        assertThat(QuoteMargins.onCost(d("5"), null)).isNull();
        assertThat(QuoteMargins.onCost(d("1"), d("3")).scale()).isEqualTo(2);
    }

    @Test
    @DisplayName("A price exactly at the floor reads exactly the policy's minimum: the same base beside it")
    void atTheFloorReadsTheMinimum() {
        Tier atFloor = tier("1200", "1000", "1200", "20");
        assertThat(atFloor.marginOnCostPercent()).isEqualByComparingTo(atFloor.minMarkupPercent());
        assertThat(tier("900", "800", "900", "12.5").marginOnCostPercent()).isEqualByComparingTo("12.50");
        assertThat(tier("700", "0", "700", "0").marginOnCostPercent()).as("no cost, no percent").isNull();
    }

    @Test
    @DisplayName("Lines add up exactly, a reversal negative; the percent of a sum is total margin / total cost")
    void sums() {
        Tier sold = new Tier(1, d("1100"), d("1000"), d("1200"), d("1500"), d("20"), d("50"), "SKU",
                Zone.BELOW_FLOOR, true, null);
        Line small = new Line(null, "Q", 1, "A", null, null, 3, 10, d("1100"), d("1000"), Zone.BELOW_FLOOR, false,
                List.of(sold));
        Tier cheap = new Tier(1, d("450"), d("500"), d("600"), d("750"), d("20"), d("50"), "SKU", Zone.BELOW_COST,
                true, null);
        Line loss = new Line(null, "Q", 2, "B", null, null, 4, 12, d("450"), d("500"), Zone.BELOW_COST, false,
                List.of(cheap));
        Line takenBack = new Line(null, "Q", 2, "B", null, null, 4, 12, d("450"), d("500"), Zone.BELOW_COST, true,
                List.of(cheap));

        assertThat(small.units()).isEqualTo(30);
        assertThat(small.revenue()).isEqualByComparingTo("33000");
        assertThat(loss.cost()).isEqualByComparingTo("24000");
        Figures total = small.figures().plus(loss.figures());
        // 600 / 54 000 = 1.11 %, not the average of +10 % and -10 %.
        assertThat(total.revenue()).isEqualByComparingTo("54600");
        assertThat(total.marginAmount()).isEqualByComparingTo("600");
        assertThat(total.marginOnCostPercent()).isEqualByComparingTo("1.11");
        assertThat(total.lines()).isEqualTo(2);
        assertThat(takenBack.units()).as("cartons and units stay positive").isEqualTo(48);
        assertThat(takenBack.revenue()).isEqualByComparingTo("-21600");
        assertThat(takenBack.cost()).isEqualByComparingTo("-24000");
        assertThat(loss.figures().plus(takenBack.figures()).revenue()).as("a line and its reversal cancel")
                .isEqualByComparingTo("0");
        assertThat(sold.marginOnCostPercent()).isEqualByComparingTo("10.00");
        assertThat(cheap.marginAmount()).isEqualByComparingTo("-50");
        assertThat(Figures.NONE.marginOnCostPercent()).isNull();
    }
}
