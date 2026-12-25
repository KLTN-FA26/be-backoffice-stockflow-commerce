package com.stockflow.design.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** What a design holds of the studio's library (kltn-docs 12 §4.13, BR-27). */
class DesignDocumentLibraryRulesTest {

    private static final DesignDocumentRules.Frame FRAME = new DesignDocumentRules.Frame("TPL", "SKU",
            List.of("BODY"), Set.of());
    private static final String KEY = "a".repeat(64);
    private static final String SQUARE = "M 0 0 L 1000 0 L 1000 500 Z";

    private final Map<String, Object> library = new HashMap<>();
    private final Map<String, Object> background = new HashMap<>(Map.of("kind", "none"));
    private final Map<String, Object> shape = new HashMap<>(Map.of("id", "e1", "type", "shape", "drawing", KEY,
            "colors", List.of("#111111", "#222222")));
    private final List<Object> elements = new ArrayList<>(List.of(shape));
    private int version = 2;

    DesignDocumentLibraryRulesTest() {
        library.put(KEY, drawing(outline(0, SQUARE), outline(1, SQUARE)));
    }

    private static Map<String, Object> outline(Object slot, String d) {
        return Map.of("slot", slot, "rule", "evenodd", "d", d);
    }

    private static Map<String, Object> drawing(Object... shapes) {
        return new HashMap<>(Map.of("name", "Vòng lá", "width", 1000, "height", 500, "shapes", List.of(shapes)));
    }

    private String problem() {
        Map<String, Object> document = new HashMap<>(Map.of("schemaVersion", version, "templateCode", "TPL", "sku",
                "SKU", "library", library, "surfaces", Map.of("BODY", Map.of("background", background, "elements",
                        elements))));
        if (version == 2) {
            document.put("print", Map.of("methodCode", "FLEXO", "layout", "ONE_SIDE", "underbase", false, "inks",
                    List.of(Map.of("hex", "#111111"), Map.of("hex", "#222222"))));
        }
        return DesignDocumentRules.problem(document, FRAME);
    }

    private void pattern(String drawing, Object colours, Object scale) {
        background.putAll(Map.of("kind", "pattern", "drawing", drawing, "colors", colours, "scale", scale,
                "rotationDeg", 0));
    }

    @Test
    @DisplayName("a shape and a pattern of the document's own library are saved, with or without a base")
    void acceptsAShapeAndAPatternFromTheLibrary() {
        assertThat(problem()).isNull();
        pattern(KEY, List.of("#111111", "#111111"), 40);
        shape.put("base", Map.of("shape", "seal", "color", "#222222"));
        assertThat(problem()).isNull();
        version = 1;
        assertThat(problem()).isNull();
    }

    @Test
    @DisplayName("the pattern of the studio before the library is still saved")
    void acceptsLegacyPatternId() {
        library.clear();
        elements.clear();
        background.putAll(Map.of("kind", "pattern", "patternId", "dots", "colors", List.of("#111111", "#222222"),
                "scale", 8, "rotationDeg", 0));
        assertThat(problem()).isNull();
    }

    @Test
    @DisplayName("a drawing the document does not hold is refused in either version, hidden or not")
    void refusesAShapeWhoseDrawingIsMissing() {
        shape.put("drawing", "b".repeat(64));
        assertThat(problem()).contains("not in the document's library");
        shape.put("hidden", true);
        assertThat(problem()).contains("not in the document's library");
        version = 1;
        assertThat(problem()).contains("not in the document's library");
        shape.put("drawing", KEY);
        assertThat(problem()).isNull();
        pattern("b".repeat(64), List.of("#111111"), 40);
        assertThat(problem()).contains("The background").contains("not in the document's library");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "M 0 0 H 10", "m 0 0 L 1 1", "M NaN 0", "M 0 1e3", "M 0 0  L 1 1", "L 1 1",
            "M 10001 0", "M 0 0 L 1", "M 0 0 url(x)"})
    @DisplayName("an outline outside the grammar is refused")
    void refusesABadOutline(String d) {
        library.put(KEY, drawing(outline(0, d), outline(1, SQUARE)));
        assertThat(problem()).contains("cannot be read");
    }

    @Test
    @DisplayName("a library entry of any other shape is refused")
    void refusesABadLibraryEntry() {
        library.put(KEY, drawing(outline(0, SQUARE), outline(2, SQUARE)));
        assertThat(problem()).contains("slots leave out a number");
        library.put(KEY, drawing(outline(0, SQUARE), outline(4, SQUARE)));
        assertThat(problem()).contains("a slot is 0 to 3");
        library.put(KEY, drawing(outline(0, SQUARE), outline(0.5, SQUARE)));
        assertThat(problem()).contains("a slot is 0 to 3");
        library.put(KEY, drawing(outline(0, "M 0 0" + " L 1 1".repeat(10_000))));
        assertThat(problem()).contains("longer than 60000");
        library.put(KEY, drawing());
        assertThat(problem()).contains("at least one");
        library.put(KEY, "x");
        assertThat(problem()).contains("must be an object");
        Map<String, Object> named = drawing(outline(0, SQUARE), outline(1, SQUARE));
        named.put("name", "x".repeat(101));
        library.put(KEY, named);
        assertThat(problem()).contains("a name of at most 100");
        Map<String, Object> wide = drawing(outline(0, SQUARE), outline(1, SQUARE));
        wide.put("width", 1001);
        library.put(KEY, wide);
        assertThat(problem()).contains("a side is over 0");
        library.put(KEY, drawing(outline(0, SQUARE), outline(1, SQUARE)));
        library.put("A".repeat(64), drawing(outline(0, SQUARE)));
        assertThat(problem()).contains("no valid key");
    }

    @Test
    @DisplayName("ink outside the frame would escape the print area check: refused for a shape, usual for a pattern")
    void refusesAShapeDrawingThatSticksOutOfItsFrame() {
        library.put(KEY, drawing(outline(0, "M 0 0 L 1001 0 L 1000 500.9 Z"), outline(1, SQUARE)));
        assertThat(problem()).as("a unit is rounding").isNull();
        library.put(KEY, drawing(outline(0, "M 0 0 L 1000 0 L 1000 502 Z"), outline(1, SQUARE)));
        assertThat(problem()).contains("leaves its frame");
        elements.clear();
        pattern(KEY, List.of("#111111", "#222222"), 40);
        assertThat(problem()).isNull();
    }

    @Test
    @DisplayName("one colour for each slot, each an ink, and never passed over")
    void refusesWrongColours() {
        shape.put("colors", List.of("#111111"));
        assertThat(problem()).contains("needs 2 colors");
        version = 1;
        assertThat(problem()).contains("needs 2 colors");
        version = 2;
        shape.remove("colors");
        assertThat(problem()).as("not read as a drawing without strokes").contains("needs 2 colors");
        shape.put("colors", List.of("#111111", "#333333"));
        assertThat(problem()).contains("#333333").contains("not one of print.inks");
        shape.put("hidden", true);
        assertThat(problem()).as("a hidden element prints nothing").isNull();
        shape.put("hidden", false);
        shape.put("colors", List.of("#111111", "#222222"));
        shape.put("base", Map.of("shape", "circle", "color", "#333333"));
        assertThat(problem()).contains("base").contains("not one of print.inks");
        shape.put("base", Map.of("shape", "star", "color", "#111111"));
        assertThat(problem()).contains("base.shape");
        shape.remove("base");
        pattern(KEY, List.of("#111111", "#333333"), 40);
        assertThat(problem()).contains("not one of print.inks");
        pattern(KEY, List.of("#111111"), 40);
        assertThat(problem()).contains("needs 2 colors");
    }

    @Test
    @DisplayName("a tile is 15 to 120 mm wide")
    void tiles() {
        for (Object scale : List.of(15, 120, 40.5)) {
            pattern(KEY, List.of("#111111", "#222222"), scale);
            assertThat(problem()).isNull();
        }
        for (Object scale : List.of(14, 121, "40")) {
            pattern(KEY, List.of("#111111", "#222222"), scale);
            assertThat(problem()).contains("15 to 120 mm");
        }
    }

    @Test
    @DisplayName("texts of one group name it, with an id a studio could have made")
    void acceptsATextGroup() {
        Map<String, Object> text = new HashMap<>(Map.of("id", "t1", "type", "text", "color", "#111111"));
        elements.add(text);
        assertThat(problem()).isNull();
        for (Object id : new Object[] {"g", "g".repeat(64)}) {
            text.put("groupId", id);
            assertThat(problem()).isNull();
        }
        for (Object id : new Object[] {"", "g".repeat(65), 7}) {
            text.put("groupId", id);
            assertThat(problem()).contains("groupId");
        }
    }
}
