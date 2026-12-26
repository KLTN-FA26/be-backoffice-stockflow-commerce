package com.stockflow.design.internal.domain;

import com.stockflow.product.api.BagModel;
import com.stockflow.product.api.BoxModel;
import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintAreaShape;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The artwork form of a tapered cup decides the surface its layout is measured on (owner decision N1): the developed
 * sector, or under RECT_MEDIAN a rectangle over the same u and v - the wall's median circumference by the band - as the
 * studio draws it. A straight cup and a bag face are rectangles either way.
 */
class PrintSurfaceArtworkFormTest {

    private static final CupModel TAPERED = new CupModel(90, 60, 110, 3, 6, 8, "paper-white");
    private static final CupModel STRAIGHT = new CupModel(80, 80, 100, 3, 5, 5, "pet-clear");
    private static final PrintArea BODY = new PrintArea("BODY", "Thân", 0, 0, 280, 104, new PrintAreaShape.Rect(),
            "body");

    @Test
    void rectMedian_isARectOverTheSectorsUAndV() {
        PrintSurface sector = PrintSurface.of(TAPERED, BODY);
        PrintSurface rect = PrintSurface.of(TAPERED, BODY, PrintArtwork.RECT_MEDIAN);

        assertThat(sector.sector()).isTrue();
        assertThat(rect.sector()).isFalse();
        assertThat(rect.uFrom()).isCloseTo(sector.uFrom(), within(1e-9));
        assertThat(rect.uTo()).isCloseTo(sector.uTo(), within(1e-9));
        assertThat(rect.vFrom()).isCloseTo(sector.vFrom(), within(1e-9));
        assertThat(rect.vTo()).isCloseTo(sector.vTo(), within(1e-9));
    }

    @Test
    void rectMedian_widthIsPiTimesTheSumOfRadii_heightIsTheBand() {
        PrintSurface rect = PrintSurface.of(TAPERED, BODY, PrintArtwork.RECT_MEDIAN);

        assertThat(rect.around()).isCloseTo(Math.PI * 75, within(1e-9));
        assertThat(rect.band()).isCloseTo(Math.hypot(110, 15) - 6 - 8, within(1e-9));
    }

    @Test
    void straightCupBagAndBox_areTheSameWhateverTheForm() {
        PrintSurface straight = PrintSurface.of(STRAIGHT, BODY, PrintArtwork.RECT_MEDIAN);
        assertThat(straight).isEqualTo(PrintSurface.of(STRAIGHT, BODY));

        BagModel bag = new BagModel(260, 120, 320, 40, 20, "kraft-brown");
        PrintArea front = new PrintArea("FRONT", "Mặt trước", 0, 0, 260, 260, new PrintAreaShape.Rect(), "front");
        assertThat(PrintSurface.of(bag, front, PrintArtwork.RECT_MEDIAN)).isEqualTo(PrintSurface.of(bag, front));

        BoxModel box = new BoxModel(200, 150, 80, "kraft-white");
        PrintArea lid = new PrintArea("TOP", "Mặt nắp", 0, 0, 200, 150, new PrintAreaShape.Rect(), "top");
        PrintSurface face = PrintSurface.of(box, lid);
        assertThat(PrintSurface.of(box, lid, PrintArtwork.RECT_MEDIAN)).isEqualTo(face);
        // The whole lid, from its hinge (v = 0) to its front edge: nothing is folded away from it.
        assertThat(face.sector()).isFalse();
        assertThat(face.uTo() - face.uFrom()).isCloseTo(200, within(1e-9));
        assertThat(face.vFrom()).isCloseTo(0, within(1e-9));
        assertThat(face.vTo()).isCloseTo(150, within(1e-9));
    }

    @Test
    void noForm_orFlatDeveloped_isTheSector() {
        assertThat(PrintSurface.of(TAPERED, BODY, null).sector()).isTrue();
        assertThat(PrintSurface.of(TAPERED, BODY, PrintArtwork.FLAT_DEVELOPED).sector()).isTrue();
    }
}
