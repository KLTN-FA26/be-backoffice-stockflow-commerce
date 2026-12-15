package com.stockflow.order.internal.domain;

import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;

import static com.stockflow.order.internal.domain.CostSheetTest.refused;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The band's rounding (ADR-0021; KE-HOACH 3.3): the floor up to 1 VND, the suggested price up to the step, exact
 * decimals - an edge table over steps 1, 50 and 1000 and fractional percents.
 */
class PriceBandTest {

    @ParameterizedTest(name = "cost {0}, {1}% / {2}%, step {3} -> floor {4}, suggested {5}")
    @CsvSource({
            // cost, min%, target%, step, floor, suggested
            "1000, 10, 30, 1, 1100, 1300",
            "1000, 10, 30, 50, 1100, 1300",
            "1000, 10, 30, 1000, 1100, 2000",
            "777, 10, 30, 1, 855, 1011",          // 854.7 -> 855; 1010.1 -> 1011
            "777, 10, 30, 50, 855, 1050",         // 1010.1 -> 21 steps of 50
            "777, 10, 30, 1000, 855, 2000",
            "333, 12.5, 12.5, 1, 375, 375",       // 374.625 both, min = target
            "333, 12.5, 12.5, 10, 375, 380",      // the step moves the suggested price only
            "1, 0.01, 0.01, 1, 2, 2",             // 1.0001 rounds up to 2
            "100, 0, 0, 1, 100, 100",             // 0 %: the floor is the cost
            "100, 0, 0, 1000, 100, 1000",
            "1000, 10, 30, 100, 1100, 1300",      // exact multiples are not pushed up
            "999999999, 1000, 1000, 1, 10999999989, 10999999989"
    })
    void edges(String cost, String min, String target, int step, String floor, String suggested) {
        PriceBand band = PriceBand.of(new BigDecimal(cost), MarginPair.of(min, target), MarginLayer.DEFAULT, step);

        assertThat(band.floorUnitPrice()).isEqualByComparingTo(floor);
        assertThat(band.suggestedUnitPrice()).isEqualByComparingTo(suggested);
        assertThat(band.floorUnitPrice().scale()).isZero();
        assertThat(band.unitCost()).isLessThanOrEqualTo(band.floorUnitPrice());
        assertThat(band.floorUnitPrice()).isLessThanOrEqualTo(band.suggestedUnitPrice());
    }

    @Test
    @DisplayName("Markup on cost is not margin on price: 25 % on 1,000 is 1,250, a margin of 20 %")
    void marginOnPrice() {
        PriceBand band = PriceBand.of(new BigDecimal("1000"), MarginPair.of("25", "50"), MarginLayer.SKU, 1);

        assertThat(band.floorUnitPrice()).isEqualByComparingTo("1250");
        assertThat(band.floorMarginOnPricePercent()).isEqualByComparingTo("20.00");
        assertThat(band.suggestedMarginOnPricePercent()).isEqualByComparingTo("33.33");
        assertThat(band.marginOnPricePercent(new BigDecimal("900"))).isEqualByComparingTo("-11.11");
        assertThat(band.marginOnPricePercent(BigDecimal.ZERO)).isNull();
        assertThat(band.layer()).isEqualTo(MarginLayer.SKU);
    }

    @Test
    @DisplayName("Refused: a cost of 0 or a fraction of a dong, a step that is not offered")
    void refusedBands() {
        refused(() -> PriceBand.of(BigDecimal.ZERO, MarginPair.of("10", "30"), MarginLayer.DEFAULT, 1),
                ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks.unitCost");
        refused(() -> PriceBand.of(new BigDecimal("10.5"), MarginPair.of("10", "30"), MarginLayer.DEFAULT, 1),
                ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks.unitCost");
        refused(() -> PriceBand.of(BigDecimal.TEN, MarginPair.of("10", "30"), MarginLayer.DEFAULT, 20),
                ErrorCode.MARGIN_POLICY_INVALID, "suggestedPriceStep");
    }
}
