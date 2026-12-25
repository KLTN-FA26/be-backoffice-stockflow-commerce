package com.stockflow.design.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The numbers the storefront's base tests share: a frame of 40 × 30 mm. */
class LibraryBaseTest {

    @ParameterizedTest
    @CsvSource({"circle,55,55", "ellipse,62.23,46.67", "square,44,44", "rounded,44,44", "hexagon,63.05,54.61",
            "seal,59.40,59.40"})
    @DisplayName("each base is as large as the studio draws it")
    void sizes(String shape, double width, double height) {
        LibraryBase.Size size = LibraryBase.size(shape, 40, 30);
        assertThat(size.width()).isCloseTo(width, within(0.01));
        assertThat(size.height()).isCloseTo(height, within(0.01));
    }

    @Test
    @DisplayName("the frame's corners lie inside every base, whatever its proportions")
    void holdsTheFrame() {
        for (double[] frame : new double[][] {{40, 30}, {30, 40}, {100, 5}, {5, 100}, {10, 10}}) {
            double x = frame[0] / 2;
            double y = frame[1] / 2;
            LibraryBase.Size circle = LibraryBase.size("circle", frame[0], frame[1]);
            assertThat(Math.hypot(x, y)).isLessThan(circle.width() / 2);
            LibraryBase.Size ellipse = LibraryBase.size("ellipse", frame[0], frame[1]);
            assertThat(Math.pow(2 * x / ellipse.width(), 2) + Math.pow(2 * y / ellipse.height(), 2)).isLessThan(1);
            LibraryBase.Size hexagon = LibraryBase.size("hexagon", frame[0], frame[1]);
            assertThat(y).isLessThan(hexagon.height() / 2);
            assertThat(Math.sqrt(3) * x + y).as("the slanted sides").isLessThan(hexagon.height());
            for (String shape : LibraryBase.SHAPES) {
                LibraryBase.Size size = LibraryBase.size(shape, frame[0], frame[1]);
                assertThat(size.width()).isGreaterThan(frame[0]);
                assertThat(size.height()).isGreaterThan(frame[1]);
            }
        }
        assertThatIllegalArgumentException().isThrownBy(() -> LibraryBase.size("star", 1, 1));
    }
}
