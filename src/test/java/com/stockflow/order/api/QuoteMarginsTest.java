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

/** The one rounding rule of the margin report and how lines add up, by hand. */
class QuoteMarginsTest {

    private static BigDecimal d(String value) {
        return new BigDecimal(value);
    }

    @Test
    @DisplayName("Margin percent = margin x 100 / price, two decimals, half up; null for a price of 0")
    void percent() {
        assertThat(QuoteMargins.percentOf(d("3000"), d("33000"))).isEqualByComparingTo("9.09");      // 9.0909
        assertThat(QuoteMargins.percentOf(d("24000"), d("84000"))).isEqualByComparingTo("28.57");    // 28.5714
        assertThat(QuoteMargins.percentOf(d("1"), d("8"))).isEqualByComparingTo("12.50");            // exact
        assertThat(QuoteMargins.percentOf(d("1"), d("16"))).isEqualByComparingTo("6.25");
        assertThat(QuoteMargins.percentOf(d("1"), d("32"))).as("3.125 half up").isEqualByComparingTo("3.13");
        assertThat(QuoteMargins.percentOf(d("-1"), d("32"))).as("-3.125 half up, away from 0")
                .isEqualByComparingTo("-3.13");
        assertThat(QuoteMargins.percentOf(d("-2400"), d("21600"))).isEqualByComparingTo("-11.11");
        assertThat(QuoteMargins.percentOf(d("5"), BigDecimal.ZERO)).isNull();
        assertThat(QuoteMargins.percentOf(d("24600"), d("138600")).scale()).isEqualTo(2);
    }

    @Test
    @DisplayName("Lines add up exactly; the percent of a sum is worked out from the sums, never averaged")
    void sums() {
        Tier sold = new Tier(1, d("1100"), d("1000"), d("1200"), d("1500"), d("20"), d("50"), "SKU",
                Zone.BELOW_FLOOR, true, null);
        Line small = new Line(null, "Q", 1, "A", null, null, 3, 10, d("1100"), d("1000"), Zone.BELOW_FLOOR,
                List.of(sold));
        Tier cheap = new Tier(1, d("450"), d("500"), d("600"), d("750"), d("20"), d("50"), "SKU", Zone.BELOW_COST,
                true, null);
        Line loss = new Line(null, "Q", 2, "B", null, null, 4, 12, d("450"), d("500"), Zone.BELOW_COST,
                List.of(cheap));

        assertThat(small.units()).isEqualTo(30);
        assertThat(small.revenue()).isEqualByComparingTo("33000");
        assertThat(loss.cost()).isEqualByComparingTo("24000");
        Figures total = small.figures().plus(loss.figures());
        // 33 000 + 21 600 = 54 600; 30 000 + 24 000 = 54 000; 600 / 54 600 = 1.0989 %, not (9.09 - 11.11) / 2.
        assertThat(total.revenue()).isEqualByComparingTo("54600");
        assertThat(total.marginAmount()).isEqualByComparingTo("600");
        assertThat(total.marginPercent()).isEqualByComparingTo("1.10");
        assertThat(total.lines()).isEqualTo(2);
        assertThat(sold.marginPercent()).isEqualByComparingTo("9.09");
        assertThat(cheap.marginAmount()).isEqualByComparingTo("-50");
        assertThat(Figures.NONE.marginPercent()).isNull();
    }
}
