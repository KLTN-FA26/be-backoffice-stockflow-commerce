package com.stockflow.design.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The outline grammar a drawing keeps and a design document brings back. */
class LibraryPathTest {

    @Test
    void readsTheFourCommands() {
        assertThat(LibraryPath.parse("M 0 0 L 10 0 C 1 2.5 -3 4 5 6 Z")).extracting(LibraryPath.Cmd::c)
                .containsExactly('M', 'L', 'C', 'Z');
    }

    @Test
    void boundsFollowTheCurveNotItsHandles() {
        LibraryPath.Bounds b = LibraryPath.bounds("M 0 0 C 0 100 100 100 100 0 Z");
        assertThat(b.maxY()).isCloseTo(75, within(0.01));
        assertThat(b.maxX()).isCloseTo(100, within(0.01));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "L 0 0", "M 0 0 l 1 1", "M 0 0 H 5", "M 0 0 L 1", "M 0 0  L 1 1", "M 0 0 L 1 1 ",
            "M 0 0 L NaN 1", "M 0 0 L 1e3 1", "M 0 0 L 10001 1", "M 0,0", "M 0 0 1 1", "M 0 0 L Infinity 0",
            "M 0 0 L 0.123456789 0", "M 0 0 L . 0", "M 0 0 L - 0", "M 0 0 Z Z L 1 1"})
    void refusesAnythingElse(String d) {
        assertThatThrownBy(() -> LibraryPath.parse(d)).isInstanceOf(IllegalArgumentException.class);
    }
}
