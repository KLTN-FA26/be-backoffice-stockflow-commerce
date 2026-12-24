package com.stockflow.design.internal.typesetting;

import com.stockflow.product.api.PrintFont;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * A text laid out as the studio lays it out, from the widths its canvas measured ({@code design/font-metrics.json.gz}).
 * The expected widths are the studio's own: Chrome's {@code measureText} on the whole string, in the studio's font CSS.
 */
class TextMetricsTest {

    /** 10 mm type: the size in pt the studio stores for a 10 mm em. */
    private static final double TEN_MM_PT = 10 / (25.4 / 72);

    @Test
    void aLineIsAsWideAsTheStudioMeasuresItInEachWeight() {
        // measureText at 1000 px: 12.090 em bold, 11.739 em regular.
        var bold = TextMetrics.measure("montserrat", true, false, TEN_MM_PT, 1.2, 0, "KHUYẾN MÃI ĐẶC BIỆT");
        var regular = TextMetrics.measure("montserrat", false, false, TEN_MM_PT, 1.2, 0, "KHUYẾN MÃI ĐẶC BIỆT");
        assertThat(bold).hasValueSatisfying(size -> {
            assertThat(size.widthMm()).isCloseTo(120.90, within(0.3));
            assertThat(size.heightMm()).isCloseTo(12, within(1e-9));
        });
        assertThat(regular).hasValueSatisfying(size -> assertThat(size.widthMm()).isCloseTo(117.39, within(0.3)));
        // A script face with contextual forms: still within a third of a percent.
        assertThat(TextMetrics.measure("pacifico", false, false, TEN_MM_PT, 1.2, 0, "Cà phê sữa đá"))
                .hasValueSatisfying(size -> assertThat(size.widthMm()).isCloseTo(55.73, within(0.2)));
    }

    @Test
    void theBoxIsTheWidestLineAndEveryLineTall() {
        // "Ly nhựa PET" 4.233 em, "500ml" 2.419 em.
        assertThat(TextMetrics.measure("oswald", false, false, TEN_MM_PT, 1.2, 0, "Ly nhựa PET\n500ml"))
                .hasValueSatisfying(size -> {
                    assertThat(size.widthMm()).isCloseTo(42.33, within(0.15));
                    assertThat(size.heightMm()).isCloseTo(24, within(1e-9));
                });
    }

    @Test
    void letterSpacingIsAddedBetweenTheLettersAReaderSees() {
        // "Xin chào" in italic: 4.165 em, and 7 gaps of 0.1 em ("à" composed or not is one letter).
        assertThat(TextMetrics.measure("be-vietnam-pro", false, true, TEN_MM_PT, 1.2, 0.1, "Xin chào"))
                .hasValueSatisfying(size -> assertThat(size.widthMm()).isCloseTo(48.65, within(0.15)));
        assertThat(TextMetrics.measure("be-vietnam-pro", false, true, TEN_MM_PT, 1.2, 0.1, "Xin chào"))
                .hasValueSatisfying(size -> assertThat(size.widthMm()).isCloseTo(48.65, within(0.15)));
    }

    @Test
    void italicOnlyWhereTheFamilyHasItAndNothingOutsideTheTable() {
        assertThat(TextMetrics.measure("oswald", false, true, TEN_MM_PT, 1.2, 0, "500ml"))
                .isEqualTo(TextMetrics.measure("oswald", false, false, TEN_MM_PT, 1.2, 0, "500ml"));
        assertThat(TextMetrics.measure("COMIC", false, false, TEN_MM_PT, 1.2, 0, "A")).isEmpty();
        // An emoji is drawn by the browser in some other font: unmeasured, the caller checks the anchor.
        assertThat(TextMetrics.measure("montserrat", false, false, TEN_MM_PT, 1.2, 0, "Hi 😀")).isEmpty();
    }

    @Test
    void theFontsAddedForTextTemplatesAreMeasuredAsTheStudioDrawsThem() {
        // measureText at 1000 px: Mali bold 7.248 em, Bungee 6.772 em, Great Vibes 3.622 em.
        assertThat(TextMetrics.measure("mali", true, false, TEN_MM_PT, 1.2, 0, "Cà phê sữa đá"))
                .hasValueSatisfying(size -> assertThat(size.widthMm()).isCloseTo(72.48, within(0.25)));
        assertThat(TextMetrics.measure("bungee", false, false, TEN_MM_PT, 1.2, 0, "KHUYẾN MÃI"))
                .hasValueSatisfying(size -> assertThat(size.widthMm()).isCloseTo(67.72, within(0.25)));
        assertThat(TextMetrics.measure("great-vibes", false, false, TEN_MM_PT, 1.2, 0, "Cảm ơn bạn"))
                .hasValueSatisfying(size -> assertThat(size.widthMm()).isCloseTo(36.22, within(0.25)));
    }

    /** A font offered without its widths would leave the preflight guessing where its texts end. */
    @ParameterizedTest
    @EnumSource(PrintFont.class)
    void everyFontOfferedIsMeasured(PrintFont font) throws IOException {
        assertThat(TextMetrics.measure(font.code(), false, false, TEN_MM_PT, 1.2, 0, "Ế Ợ ₫ 50% – “Đ”")).isPresent();
        assertThat(TextMetrics.measure(font.code(), true, false, TEN_MM_PT, 1.2, 0, "Ế")).isPresent();
        // Read from the table: an italic it lacks is measured as the upright one, and Mali's are as wide.
        try (var in = new GZIPInputStream(getClass().getResourceAsStream("/design/font-metrics.json.gz"))) {
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8).contains(
                    "\"" + font.code() + "|italic|700\"")).isEqualTo(font.hasItalic());
        }
    }
}
