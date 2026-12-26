package com.stockflow.order.internal.controller.dto;

import com.stockflow.design.api.DesignPrint;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** What a line says of its design's print beside the SKU. */
class LinePrintResponseTest {

    private static DesignPrint print(Integer minimum, String modelKind) {
        return new DesignPrint("OFFSET", "In offset", "ONE_SIDE", 2, 2, null, List.of(), minimum, 7, modelKind);
    }

    @Test
    @DisplayName("A line says the kind of product: one side of a box is its lid (owner decision 2026-12-26)")
    void modelKind() {
        assertThat(LinePrintResponse.of(print(null, "parametric-box"), 100).modelKind()).isEqualTo("parametric-box");
        assertThat(LinePrintResponse.of(print(null, null), 100).modelKind()).isNull();
    }

    @Test
    @DisplayName("The minimum is compared with the line's pieces, and with nothing when either is unknown")
    void belowMinimum() {
        assertThat(LinePrintResponse.of(print(1000, null), 999).belowMinimum()).isTrue();
        assertThat(LinePrintResponse.of(print(1000, null), 1000).belowMinimum()).isFalse();
        assertThat(LinePrintResponse.of(print(1000, null), null).belowMinimum()).isNull();
        assertThat(LinePrintResponse.of(print(null, null), 1).belowMinimum()).isNull();
    }
}
