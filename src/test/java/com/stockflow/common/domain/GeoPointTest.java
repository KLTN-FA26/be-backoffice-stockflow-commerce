package com.stockflow.common.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** kltn-docs 18 BR-13: a point is whole or absent, from a picked Goong suggestion, inside Vietnam. */
class GeoPointTest {

    private static final BigDecimal LAT = new BigDecimal("21.180561");
    private static final BigDecimal LNG = new BigDecimal("105.76239");

    @Test
    @DisplayName("no latitude, no longitude, no source: no point")
    void allAbsentIsNoPoint() {
        assertThat(GeoPoint.ofNullable(null, null, null)).isNull();
        assertThat(GeoPoint.ofNullable(null, null, " ")).isNull();
    }

    @Test
    @DisplayName("a whole point keeps six decimals, as numeric(9,6), so a value read back equals the one written")
    void scaleIsSix() {
        GeoPoint point = GeoPoint.ofNullable(LAT, LNG, "goong");
        assertThat(point.source()).isEqualTo(GeoPoint.Source.GOONG);
        assertThat(point.longitude()).isEqualByComparingTo(LNG).hasToString("105.762390");
        assertThat(point).isEqualTo(new GeoPoint(new BigDecimal("21.1805610"), new BigDecimal("105.762390"),
                GeoPoint.Source.GOONG));
    }

    @Test
    @DisplayName("half a point is refused, whichever half")
    void halfAPointIsRefused() {
        assertThatThrownBy(() -> GeoPoint.ofNullable(LAT, null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GeoPoint.ofNullable(LAT, LNG, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GeoPoint.ofNullable(null, LNG, "GOONG")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("outside Vietnam (a swapped pair) or an unknown source is refused")
    void outOfBoundsOrUnknownSourceIsRefused() {
        assertThatThrownBy(() -> GeoPoint.ofNullable(LNG, LAT, "GOONG")).hasMessageContaining("outside Vietnam");
        assertThatThrownBy(() -> GeoPoint.ofNullable(LAT, LNG, "GOOGLE")).hasMessageContaining("GOONG, PIN");
    }

    @Test
    @DisplayName("2026-12-04: a point the user dragged the map pin to is PIN")
    void aDraggedPinIsPin() {
        assertThat(GeoPoint.ofNullable(LAT, LNG, "pin").source()).isEqualTo(GeoPoint.Source.PIN);
    }
}
