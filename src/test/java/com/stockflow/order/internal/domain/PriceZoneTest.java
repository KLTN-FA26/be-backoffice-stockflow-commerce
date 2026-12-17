package com.stockflow.order.internal.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/** Where a price falls (ADR-0021; BR-Q10), on its edges, and how Sales read it. */
class PriceZoneTest {

    /** Cost 1,000, floor 1,100, suggested 1,300. */
    private static final PriceBand BAND = PriceBand.of(new BigDecimal("1000"), MarginPair.of("10", "30"),
            MarginLayer.DEFAULT, 1);

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({
            "5000, AT_OR_ABOVE_SUGGESTED",
            "1300, AT_OR_ABOVE_SUGGESTED",
            "1299.9999, DISCRETION",
            "1100, DISCRETION",
            "1099.99, BELOW_FLOOR",
            "1000, BELOW_FLOOR",
            "999.9999, BELOW_COST",
            "0, BELOW_COST"
    })
    void zones(String price, PriceZone zone) {
        assertThat(PriceZone.of(new BigDecimal(price), BAND)).isEqualTo(zone);
        assertThat(BAND.zoneOf(new BigDecimal(price))).isEqualTo(zone);
    }

    @Test
    @DisplayName("Sales never learn the cost: BELOW_COST reads BELOW_FLOOR; both wait for the Sales Manager")
    void forSales() {
        assertThat(PriceZone.BELOW_COST.forSales()).isEqualTo(PriceZone.BELOW_FLOOR);
        assertThat(PriceZone.BELOW_FLOOR.forSales()).isEqualTo(PriceZone.BELOW_FLOOR);
        assertThat(PriceZone.DISCRETION.forSales()).isEqualTo(PriceZone.DISCRETION);
        assertThat(PriceZone.AT_OR_ABOVE_SUGGESTED.forSales()).isEqualTo(PriceZone.AT_OR_ABOVE_SUGGESTED);
        assertThat(PriceZone.BELOW_COST.needsApproval()).isTrue();
        assertThat(PriceZone.BELOW_FLOOR.needsApproval()).isTrue();
        assertThat(PriceZone.DISCRETION.needsApproval()).isFalse();
        assertThat(PriceZone.AT_OR_ABOVE_SUGGESTED.needsApproval()).isFalse();
    }

    @Test
    @DisplayName("min = target: no discretion zone - at the floor is at the suggested price")
    void noDiscretion() {
        PriceBand flat = PriceBand.of(new BigDecimal("1000"), MarginPair.of("20", "20"), MarginLayer.DEFAULT, 1);
        assertThat(flat.zoneOf(new BigDecimal("1200"))).isEqualTo(PriceZone.AT_OR_ABOVE_SUGGESTED);
        assertThat(flat.zoneOf(new BigDecimal("1199"))).isEqualTo(PriceZone.BELOW_FLOOR);
    }
}
