package com.stockflow.design.internal.domain;

import com.stockflow.common.json.CanonicalJson;
import java.util.List;
import java.util.Map;

/**
 * A drawing of the design library as the studio paints it (kltn-docs 12 §4.13): filled outlines in paint order, in a
 * frame whose longer side is {@value #LONG_SIDE}, each painted in one of the drawing's colours.
 *
 * @param colours the colour each slot was drawn in, the one that shows most first; {@code #RRGGBB}
 */
public record LibraryDrawing(double width, double height, List<Shape> shapes, List<String> colours) {

    public static final int MAX_COLOURS = 4;
    /** Characters of all outlines together: about 16 different drawings of the heaviest kind fit in one design. */
    public static final int MAX_PATH_LENGTH = 60_000;
    static final int LONG_SIDE = 1000;

    /**
     * @param rule {@code nonzero} or {@code evenodd}
     * @param d    an outline in {@link LibraryPath}'s grammar
     */
    public record Shape(int slot, String rule, String d) {
    }

    /**
     * What names this geometry in a design: the SHA-256 of its canonical JSON, colours left out. The same outlines are
     * kept once however often they are placed; an item whose file was replaced has another key.
     */
    public String key() {
        List<Object> outlines = shapes.stream().<Object>map(shape -> Map.of(
                "slot", shape.slot(), "rule", shape.rule(), "d", shape.d())).toList();
        return CanonicalJson.sha256Hex(CanonicalJson.canonical(
                Map.of("width", width, "height", height, "shapes", outlines)));
    }
}
