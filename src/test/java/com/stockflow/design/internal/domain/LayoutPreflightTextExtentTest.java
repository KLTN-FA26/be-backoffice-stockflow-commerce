package com.stockflow.design.internal.domain;

import com.stockflow.common.json.CanonicalJson;
import com.stockflow.product.api.BagModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintAreaShape;
import com.stockflow.product.api.PrintConfig;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A text's lines, measured with the studio's widths ({@code TextMetrics}), are held to the print area as an image is:
 * a text anchored on the area whose tail runs past the edge is caught by the server, not only by the studio.
 */
class LayoutPreflightTextExtentTest {

    private static final double TEN_MM_PT = 10 / (25.4 / 72);

    /** A bag face: 200 x 300 mm, the area from 0 to 200 across. */
    private static PrintConfig bag() {
        return new PrintConfig(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SKU", "T", "Template", 300,
                List.of("image/png"), 20, null, true, new BagModel(200, 80, 300, 40, 0, "kraft-brown"),
                List.of(new PrintArea("FRONT", "Mặt trước", 0, 0, 200, 300, new PrintAreaShape.Rect(), "front")),
                null, null, 0);
    }

    /** "KHUYẾN MÃI ĐẶC BIỆT" in Montserrat bold, 10 mm type: 120.9 mm wide, centred on {@code u}. */
    private static Object promo(String fontCode, double u) {
        String text = "{\"id\":\"t\",\"type\":\"text\",\"content\":\"KHUYẾN MÃI ĐẶC BIỆT\",\"fontCode\":\"" + fontCode
                + "\",\"sizePt\":" + TEN_MM_PT + ",\"color\":\"#1A1A1A\",\"align\":\"center\",\"bold\":true,"
                + "\"italic\":false,\"letterSpacingEm\":0,\"lineHeight\":1.2,"
                + "\"placement\":{\"u\":" + u + ",\"v\":150,\"rotationDeg\":0,\"scale\":1}}";
        return CanonicalJson.parse("{\"surfaces\":{\"FRONT\":{\"background\":{\"kind\":\"none\"},\"elements\":["
                + text + "]}}}");
    }

    private static List<String> rules(Object document) {
        return LayoutPreflight.check(document, bag(), Map.of()).stream().map(LayoutPreflight.Issue::rule).toList();
    }

    @Test
    void aTextWhoseTailRunsPastTheEdgeIsOutsideThoughItsAnchorIsOnTheArea() {
        assertThat(rules(promo("montserrat", 100))).isEmpty();
        // Anchored at 50 mm, the line runs from about -10 to 110 mm.
        assertThat(rules(promo("montserrat", 50))).containsExactly("OUTSIDE_PRINT_AREA");
    }

    @Test
    void aTextTheStudioPassedRightAtTheEdgeIsNotRefused() {
        // Right edge at 200.5 mm: within the slack for a measurement a hair off the studio's.
        assertThat(rules(promo("montserrat", 200.5 - 120.9 / 2))).isEmpty();
        // Right edge at 203 mm: past it.
        assertThat(rules(promo("montserrat", 203 - 120.9 / 2))).containsExactly("OUTSIDE_PRINT_AREA");
    }

    @Test
    void aTextInAFontTheTableDoesNotHoldIsCheckedAtItsAnchor() {
        assertThat(rules(promo("COMIC", 50))).isEmpty();
        assertThat(rules(promo("COMIC", -5))).containsExactly("OUTSIDE_PRINT_AREA");
    }
}
