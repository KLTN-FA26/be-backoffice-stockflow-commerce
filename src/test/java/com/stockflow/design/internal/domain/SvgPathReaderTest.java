package com.stockflow.design.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Every command of the SVG path grammar, however tightly an exporter packs it. */
class SvgPathReaderTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "M10 10h20v20H10z | 10 | 10 | 30 | 30",
            "m10,10 20,0 0,20-20,0z | 10 | 10 | 30 | 30",
            "M.5.5-1-1 2-1z | -1 | -1 | 2 | 0.5",
            "M1e1 1E1l+5 5e-1 | 10 | 10 | 15 | 10.5",
            "M0 0C0 10 10 10 10 0S20-10 20 0z | 0 | -7.5 | 20 | 7.5",
            "M0 0Q5 10 10 0T20 0z | 0 | -5 | 20 | 5",
            "M0 0a5 5 0 0110 0z | 0 | -5 | 10 | 0",
            "M0 0A5 5 0 1 0 10 0z | 0 | 0 | 10 | 5",
            "M0 0a1 1 0 0010 0z | 0 | 0 | 10 | 5",
            "M0 0A0 5 0 0 0 10 4z | 0 | 0 | 10 | 4",
            "M5 5zl5 5 0-5z | 5 | 5 | 10 | 10"})
    void reads(String d, double minX, double minY, double maxX, double maxY) {
        Path2D path = SvgPathReader.read(d);
        Rectangle2D b = path.getBounds2D();
        assertThat(b.getMinX()).isCloseTo(minX, within(0.01));
        assertThat(b.getMinY()).isCloseTo(minY, within(0.01));
        assertThat(b.getMaxX()).isCloseTo(maxX, within(0.01));
        assertThat(b.getMaxY()).isCloseTo(maxY, within(0.01));
    }

    @Test
    void anEmptyPathIsNoPath() {
        assertThat(SvgPathReader.read("  ").getCurrentPoint()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"L1 1", "M1", "M0 0L1", "M0 0X1 1", "M0 0 C1 1 2 2 3", "M0 0 5", "M0 0a5 5 0 2 1 9 9",
            "M--1 0", "M0 0L1e400 0", "M0 0,,1 1"})
    void refuses(String d) {
        assertThatThrownBy(() -> SvgPathReader.read(d)).isInstanceOf(IllegalArgumentException.class);
    }
}
