package com.stockflow.design.internal.domain;

import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintAreaShape;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.PrintOption;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The print file's page follows the surface the layout is measured on (owner decision N1): under RECT_MEDIAN a tapered
 * wall's page is the rectangle LayoutPreflight measures on - the median circumference by the band - and under
 * FLAT_DEVELOPED, or without a print choice, the developed sector's bounding box.
 */
class PrintArtworkFormTest {

    private static final CupModel CUP = new CupModel(90, 60, 110, 3, 6, 8, "paper-white");
    private static final PrintArea BODY = new PrintArea("BODY", "Body", 0, 0, 236, 97, new PrintAreaShape.Rect(),
            "body");
    private static final PrintConfig TEMPLATE = new PrintConfig(UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), "SKU", "T", "Template", 300, List.of("image/png"), 20, null, true, CUP, List.of(BODY),
            null, null, 0);

    private static PrintOption rule(String artwork) {
        return new PrintOption(UUID.randomUUID(), UUID.randomUUID(), "SCREEN", "Screen", null, "ONE_SIDE", "SPOT", 3,
                true, true, true, "SOLID", mm("0.35"), mm("8"), mm("0.50"), mm("10"), true, "BLOCK", artwork,
                mm("200"), null, "NONE", mm("0"), mm("3"), mm("3"), mm("3"), mm("2"), UUID.randomUUID(), "TYPE",
                "Type", Map.of(), "f".repeat(64));
    }

    private static BigDecimal mm(String value) {
        return new BigDecimal(value);
    }

    @Test
    void rectMedian_pageIsTheRectThePreflightMeasuresOn() {
        PrintArtwork.Page page = PrintArtwork.pages(TEMPLATE, rule(PrintArtwork.RECT_MEDIAN)).get(0);
        PrintSurface rect = PrintSurface.of(CUP, BODY, PrintArtwork.RECT_MEDIAN);

        assertThat(page.form()).isEqualTo(PrintArtwork.RECT_MEDIAN);
        assertThat(page.printed()).isTrue();
        assertThat(page.widthMm()).isCloseTo(rect.flatWidth(), within(1e-9));
        assertThat(page.widthMm()).isCloseTo(Math.PI * 75, within(1e-9));
        assertThat(page.heightMm()).isCloseTo(rect.flatHeight(), within(1e-9));
        assertThat(page.bleedMm()).isCloseTo(2, within(1e-9));
    }

    @Test
    void flatDeveloped_orNoChoice_pageIsTheSectorsBoundingBox() {
        PrintSurface sector = PrintSurface.of(CUP, BODY);

        for (PrintArtwork.Page page : List.of(PrintArtwork.pages(TEMPLATE, rule(PrintArtwork.FLAT_DEVELOPED)).get(0),
                PrintArtwork.pages(TEMPLATE, null).get(0))) {
            assertThat(page.form()).isEqualTo(PrintArtwork.FLAT_DEVELOPED);
            assertThat(page.widthMm()).isCloseTo(sector.flatWidth(), within(1e-9));
            assertThat(page.heightMm()).isCloseTo(sector.flatHeight(), within(1e-9));
        }
    }

    @Test
    void medianStretch_ofA12ozCup_is18PerCentUpAnd17Down_asTheStudioSays() {
        assertThat(PrintArtwork.medianStretchPct(CUP)).containsExactly(18, 17);
        assertThat(PrintArtwork.medianStretchPct(new CupModel(80, 56, 92, 3, 6, 8, "paper-white")))
                .containsExactly(15, 15);
    }

    @Test
    void taperedForm_isTheMethodsForATaperedCup_andNullWhereTheFormDoesNotMatter() {
        assertThat(PrintArtwork.taperedForm(TEMPLATE, rule(PrintArtwork.RECT_MEDIAN))).isEqualTo(PrintArtwork.RECT_MEDIAN);
        assertThat(PrintArtwork.taperedForm(TEMPLATE, rule(PrintArtwork.FLAT_DEVELOPED)))
                .isEqualTo(PrintArtwork.FLAT_DEVELOPED);
        assertThat(PrintArtwork.taperedForm(TEMPLATE, null)).isNull();
        PrintConfig straight = new PrintConfig(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SKU", "S",
                "Straight", 300, List.of("image/png"), 20, null, true, new CupModel(80, 80, 100, 3, 5, 5, "pet-clear"),
                List.of(BODY), null, null, 0);
        assertThat(PrintArtwork.taperedForm(straight, rule(PrintArtwork.RECT_MEDIAN))).isNull();
    }
}
