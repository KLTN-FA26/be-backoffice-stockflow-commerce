package com.stockflow.design.internal.domain;

import com.stockflow.common.json.CanonicalJson;
import com.stockflow.design.internal.domain.LayoutPreflight.Issue;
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

/**
 * A layout is measured on the surface of its print method's artwork form (owner decision N1): under RECT_MEDIAN the
 * tapered wall is the rectangle the studio draws - straight lines stay straight - not the developed sector. Without a
 * print choice it is the sector, as before.
 */
class LayoutPreflightArtworkFormTest {

    private static final String LOGO = "0190f3a1-0000-7000-8000-000000000001";
    private static final Map<String, LayoutPreflight.Asset> ASSETS = Map.of(
            LOGO, new LayoutPreflight.Asset("image/png", 2048, 1200, 1200));
    /** A tapered 12 oz paper cup: its band runs v 6 → 103 mm below the rim, 235.6 mm round at the wall's middle. */
    private static final CupModel CUP = new CupModel(90, 60, 110, 3, 6, 8, "paper-white");
    private static final PrintConfig TEMPLATE = new PrintConfig(UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), "SKU", "T", "Template", 300, List.of("image/png"), 20, null, true, CUP,
            List.of(new PrintArea("BODY", "Body", 0, 0, 236, 97, new PrintAreaShape.Rect(), "body")), null, null, 0);
    private static final String NONE = "{\"kind\":\"none\"}";

    private static PrintOption rule(String layout, String artwork, String seamMode, String seamGapMm) {
        return new PrintOption(UUID.randomUUID(), UUID.randomUUID(), "SCREEN", "Screen", null, layout, "SPOT", 3,
                true, true, true, "SOLID", mm("0.35"), mm("8"), mm("0.50"), mm("10"), true, "BLOCK", artwork,
                "ONE_SIDE".equals(layout) ? mm("200") : null, null, seamMode, mm(seamGapMm), mm("3"), mm("3"),
                mm("3"), mm("0"), UUID.randomUUID(), "TYPE", "Type", Map.of(), "f".repeat(64));
    }

    private static BigDecimal mm(String value) {
        return value == null ? null : new BigDecimal(value);
    }

    private static double middleU() {
        PrintSurface wall = PrintSurface.of(CUP, TEMPLATE.printAreas().get(0));
        return (wall.uFrom() + wall.uTo()) / 2;
    }

    /** A straight 80 mm stroke, 1 mm wide, its centre at (u, v). */
    private static String line(double u, double v) {
        return "{\"id\":\"d\",\"type\":\"drawing\",\"strokes\":[{\"mode\":\"draw\",\"color\":\"#1A1A1A\","
                + "\"sizeMm\":1,\"points\":[[-40,0,0.5],[40,0,0.5]]}],\"placement\":{\"u\":" + u + ",\"v\":" + v
                + ",\"rotationDeg\":0,\"scale\":1}}";
    }

    private static String logo(double u, double v, double size) {
        return "{\"id\":\"logo\",\"type\":\"image\",\"assetId\":\"" + LOGO + "\",\"inks\":[\"#1A1A1A\"],"
                + "\"tone\":\"flat\",\"widthMm\":" + size + ",\"heightMm\":" + size + ",\"placement\":{\"u\":" + u
                + ",\"v\":" + v + ",\"rotationDeg\":0,\"scale\":1}}";
    }

    private static Object doc(String layout, String... elements) {
        String print = layout == null ? "" : "\"print\":{\"methodCode\":\"SCREEN\",\"layout\":\"" + layout
                + "\",\"underbase\":false,\"inks\":[{\"hex\":\"#1A1A1A\"}]},";
        return CanonicalJson.parse("{\"schemaVersion\":" + (layout == null ? 1 : 2) + ",\"templateCode\":\"T\","
                + "\"sku\":\"SKU\"," + print + "\"surfaces\":{\"BODY\":{\"background\":" + NONE + ",\"elements\":["
                + String.join(",", elements) + "]}}}");
    }

    private static List<String> rules(Object document, PrintOption rule) {
        return LayoutPreflight.assess(document, TEMPLATE, ASSETS, rule, LayoutPreflight.ImageReadings.NONE)
                .issues().stream().map(Issue::rule).toList();
    }

    @Test
    void aDrawingNearTheBandsTopIsMeasuredOnTheRectUnderRectMedian() {
        // 2 mm below the band's top: straight on the rect it stays inside; rigid on the sector its ends rise past the arc.
        Object document = doc("ONE_SIDE", line(middleU(), 8));

        assertThat(rules(document, rule("ONE_SIDE", "RECT_MEDIAN", null, null))).doesNotContain("OUTSIDE_PRINT_AREA");
        assertThat(rules(document, rule("ONE_SIDE", "FLAT_DEVELOPED", null, null))).contains("OUTSIDE_PRINT_AREA");
    }

    @Test
    void aDrawingPastTheRectsEdgeIsOutsideUnderRectMedian() {
        assertThat(rules(doc("ONE_SIDE", line(middleU(), 5.5)), rule("ONE_SIDE", "RECT_MEDIAN", null, null)))
                .contains("OUTSIDE_PRINT_AREA");
    }

    @Test
    void theFullWrapSeamSitsAtBothEndsOfUOnTheRect() {
        PrintOption wrap = rule("FULL_WRAP", "RECT_MEDIAN", "GAP", "10");

        assertThat(rules(doc("FULL_WRAP", logo(6, 50, 8)), wrap)).contains("ON_SEAM");
        assertThat(rules(doc("FULL_WRAP", logo(middleU(), 50, 8)), wrap)).doesNotContain("ON_SEAM");
    }

    @Test
    void anImageNearTheBandsTopIsMeasuredOnTheRectUnderRectMedian() {
        // An 80 mm logo whose top edge is 2 mm below the band's top: inside the rect; on the sector its top corners rise
        // past the arc (a 40 mm half-width sags about 2.4 mm at this radius).
        Object document = doc("ONE_SIDE", logo(middleU(), 48, 80));

        assertThat(rules(document, rule("ONE_SIDE", "RECT_MEDIAN", null, null))).doesNotContain("OUTSIDE_PRINT_AREA");
        assertThat(rules(document, rule("ONE_SIDE", "FLAT_DEVELOPED", null, null))).contains("OUTSIDE_PRINT_AREA");
        // Its top edge 1 mm above the band's top: cut off on the rect too.
        assertThat(rules(doc("ONE_SIDE", logo(middleU(), 45, 80)), rule("ONE_SIDE", "RECT_MEDIAN", null, null)))
                .contains("OUTSIDE_PRINT_AREA");
    }

    @Test
    void anImageBentToTheWallIsMeasuredStraightOnTheRect_asTheStudioDrawsIt() {
        // A design made when the studio forced the bend (wrap: true) is rigid on the rect, in the studio as here.
        PrintOption screen = rule("ONE_SIDE", "RECT_MEDIAN", null, null);
        for (double v : new double[] {48, 45}) {
            assertThat(rules(doc("ONE_SIDE", bent(logo(middleU(), v, 80))), screen))
                    .isEqualTo(rules(doc("ONE_SIDE", logo(middleU(), v, 80)), screen));
        }
        // On the sector the bend still counts: bent along the arc the logo near the band's top stays inside.
        assertThat(rules(doc("ONE_SIDE", bent(logo(middleU(), 48, 80))), rule("ONE_SIDE", "FLAT_DEVELOPED", null, null)))
                .doesNotContain("OUTSIDE_PRINT_AREA");
    }

    private static String bent(String element) {
        return element.replaceFirst("\\{", "{\"wrap\":true,");
    }

    @Test
    void noPrintChoice_measuresOnTheSector() {
        assertThat(rules(doc(null, line(middleU(), 8)), null)).contains("OUTSIDE_PRINT_AREA");
    }
}
