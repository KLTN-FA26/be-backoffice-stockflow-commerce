package com.stockflow.order.internal.domain;

import com.stockflow.design.api.DesignPrint;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.stockflow.order.internal.domain.PrintComparison.Difference.COLOUR_COUNT;
import static com.stockflow.order.internal.domain.PrintComparison.Difference.INKS;
import static com.stockflow.order.internal.domain.PrintComparison.Difference.LAYOUT;
import static com.stockflow.order.internal.domain.PrintComparison.Difference.METHOD;
import static com.stockflow.order.internal.domain.PrintComparison.Difference.PLATE_COUNT;
import static org.assertj.core.api.Assertions.assertThat;

/** "Compared with the previous version" (BR-Q31): which print facts differ, descriptive only. */
class PrintComparisonTest {

    private static final DesignPrint.Ink RED = new DesignPrint.Ink("#CC0000", "Đỏ", "PANTONE 186 C", false, true, false);
    private static final DesignPrint.Ink WHITE = new DesignPrint.Ink("#FFFFFF", null, null, true, false, false);
    private static final DesignPrint.Ink GOLD = new DesignPrint.Ink("#D4AF37", "Gold", null, false, true, true);

    private static DesignPrint print(String method, String layout, int colours, int plates, DesignPrint.Ink... inks) {
        return new DesignPrint(method, method, layout, colours, plates, null, List.of(inks));
    }

    @Test
    @DisplayName("The same print is no difference, whatever the inks' order, names or letter case")
    void same() {
        DesignPrint before = print("SCREEN", "ONE_SIDE", 2, 2, RED, WHITE);
        DesignPrint after = print("screen", "one_side", 2, 2, WHITE,
                new DesignPrint.Ink("#cc0000", "Red", "pantone 186 c", false, true, false));

        assertThat(PrintComparison.differences(before, after)).isEmpty();
    }

    @Test
    @DisplayName("Every fact that changed is named, in a fixed order")
    void everything() {
        DesignPrint before = print("SCREEN", "ONE_SIDE", 2, 2, RED, WHITE);
        DesignPrint after = print("OFFSET", "WRAP", 3, 4, RED, WHITE, GOLD);

        assertThat(PrintComparison.differences(before, after))
                .containsExactly(METHOD, LAYOUT, COLOUR_COUNT, PLATE_COUNT, INKS);
    }

    @Test
    @DisplayName("A new shade is an ink change even when the counts stay")
    void inkShade() {
        DesignPrint before = print("SCREEN", "ONE_SIDE", 1, 1, RED);
        DesignPrint after = print("SCREEN", "ONE_SIDE", 1, 1,
                new DesignPrint.Ink("#AA0000", "Đỏ", "PANTONE 186 C", false, true, false));

        assertThat(PrintComparison.differences(before, after)).containsExactly(INKS);
    }

    @Test
    @DisplayName("Nothing to compare - either side unknown - is no difference")
    void unknownSide() {
        DesignPrint some = print("SCREEN", "ONE_SIDE", 1, 1, RED);

        assertThat(PrintComparison.differences(null, some)).isEmpty();
        assertThat(PrintComparison.differences(some, null)).isEmpty();
    }

    @Test
    @DisplayName("A method that is gone on one side only is a method change")
    void methodGone() {
        assertThat(PrintComparison.differences(print(null, "ONE_SIDE", 1, 1), print("SCREEN", "ONE_SIDE", 1, 1)))
                .containsExactly(METHOD);
    }
}
