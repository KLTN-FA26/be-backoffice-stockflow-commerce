package com.stockflow.design.internal.service;

import com.stockflow.common.json.CanonicalJson;
import com.stockflow.product.api.PrintConfig;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The template as the studio reads it and as an approval freezes it: a kind of product written without its sizes, or a
 * face left out, could never be drawn again as approved.
 */
class TemplateShapesTest {

    @Test
    @DisplayName("a box keeps its kind, its three sizes, its board and its six faces")
    @SuppressWarnings("unchecked")
    void aBox() {
        PrintConfig box = PrintFileGeometryTest.box();

        var shape = (Map<String, Object>) CanonicalJson.parse(TemplateShapes.json(box));

        var model = (Map<String, Object>) shape.get("model");
        assertThat(model).containsOnlyKeys("kind", "widthMm", "depthMm", "heightMm", "material")
                .containsEntry("kind", "parametric-box").containsEntry("material", "kraft-white");
        assertThat(List.of("widthMm", "depthMm", "heightMm")).extracting(key -> ((Number) model.get(key)).doubleValue())
                .containsExactly(200.0, 150.0, 80.0);
        assertThat((List<Map<String, Object>>) shape.get("printAreas")).extracting(area -> area.get("code"))
                .containsExactly("TOP", "FRONT", "BACK", "LEFT", "RIGHT", "BOTTOM");
    }
}
