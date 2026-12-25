package com.stockflow.design.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.stockflow.common.json.CanonicalJson;
import com.stockflow.product.api.BagModel;
import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintAreaShape;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.ProductModel;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** An element of the studio's library is held to the print area as an image of its size is (kltn-docs 12 §4.13). */
class LayoutPreflightLibraryTest {

    private static final String LOGO = "0190f3a1-0000-7000-8000-000000000001";
    private static final Map<String, LayoutPreflight.Asset> ASSETS = Map.of(LOGO,
            new LayoutPreflight.Asset("image/png", 2048, 5000, 5000));

    private static PrintConfig template(ProductModel model, PrintArea area) {
        return new PrintConfig(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SKU", "T", "Template", 300,
                List.of("image/png"), 20, null, true, model, List.of(area), null, null, 0);
    }

    private static final PrintConfig BAG = template(new BagModel(200, 80, 300, 40, 0, "kraft-brown"),
            new PrintArea("BODY", "Mặt trước", 0, 0, 200, 300, new PrintAreaShape.Rect(), "front"));
    private static final PrintConfig CUP = template(new CupModel(90, 60, 110, 3, 6, 8, "paper-white"),
            new PrintArea("BODY", "Thân ly", 0, 0, 280, 104, new PrintAreaShape.Rect(), "body"));

    private static List<String> rules(PrintConfig template, String type, double u, double v, double turn, String rest) {
        String what = type.equals("shape") ? "\"drawing\":\"x\",\"colors\":[\"#111111\"]"
                : "\"assetId\":\"" + LOGO + "\"";
        return LayoutPreflight.check(CanonicalJson.parse("{\"schemaVersion\":1,\"surfaces\":{\"BODY\":{\"background\":"
                + "{\"kind\":\"none\"},\"elements\":[{\"id\":\"e\",\"type\":\"" + type + "\"," + what
                + ",\"widthMm\":40,\"heightMm\":30,\"placement\":{\"u\":" + u + ",\"v\":" + v + ",\"rotationDeg\":" + turn
                + ",\"scale\":1}" + rest + "}]}}}"), template, ASSETS)
                .stream().map(LayoutPreflight.Issue::rule).toList();
    }

    @Test
    @DisplayName("inside it passes; the base behind it counts")
    void baseCounts() {
        assertThat(rules(BAG, "shape", 25, 150, 0, "")).isEmpty();
        assertThat(rules(BAG, "shape", 25, 150, 0, ",\"base\":{\"shape\":\"circle\",\"color\":\"#111111\"}"))
                .containsExactly("OUTSIDE_PRINT_AREA");
        assertThat(rules(BAG, "shape", 28, 150, 0, ",\"base\":{\"shape\":\"circle\",\"color\":\"#111111\"}")).isEmpty();
        assertThat(rules(BAG, "shape", 28, 150, 0, ",\"base\":{\"shape\":\"star\",\"color\":\"#111111\"}"))
                .containsExactly("ELEMENT_INVALID");
    }

    @Test
    @DisplayName("moved, turned, flipped and wrapped, it is judged as an image of its size")
    void asAnImage() {
        int outside = 0;
        for (PrintConfig template : List.of(BAG, CUP)) {
            for (double u : new double[] {5, 18, 21, 26, 100, 185}) {
                for (double v : new double[] {10, 16, 24, 50, 90}) {
                    for (double turn : new double[] {0, 30, 90}) {
                        for (String rest : List.of("", ",\"flipX\":true", ",\"flipY\":true", ",\"wrap\":true")) {
                            List<String> image = rules(template, "image", u, v, turn, rest);
                            assertThat(rules(template, "shape", u, v, turn, rest)).isEqualTo(image);
                            outside += image.size();
                        }
                    }
                }
            }
        }
        assertThat(outside).as("the sweep reaches both answers").isBetween(1, 719);
    }

    @Test
    @DisplayName("a base of no shape cannot be read")
    void needsABaseShape() {
        assertThat(rules(BAG, "shape", 100, 150, 0, ",\"base\":{}")).containsExactly("ELEMENT_INVALID");
    }
}
