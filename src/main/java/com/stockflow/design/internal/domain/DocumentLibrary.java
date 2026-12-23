package com.stockflow.design.internal.domain;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The {@code library} of a design's document: its own copy of every drawing it uses (kltn-docs 12 §4.13, BR-27), under
 * the key the library gave it - {@code {<key>: {name, width, height, shapes: [{slot, rule, d}]}}}. Read once a save; the
 * outlines come back from the browser, so they are held to the grammar the server wrote them in.
 *
 * @param problem  why the library may not be saved, or null
 * @param drawings by key; empty with a problem
 */
record DocumentLibrary(String problem, Map<String, Drawing> drawings) {

    /** Outlines are written to a tenth; a unit is a thousandth of the drawing. */
    private static final double FRAME_TOLERANCE = 1;
    private static final int MAX_NAME = 100;

    /**
     * @param slots   how many colours it takes
     * @param inFrame whether no outline leaves its frame: only then does the frame stand for an element on the print
     *                area. A background's drawing may cross its tile, to meet the next one.
     */
    record Drawing(int slots, boolean inFrame) {
    }

    /** @param library the document's member, null when it has none */
    static DocumentLibrary of(Object library) {
        if (library == null) {
            return new DocumentLibrary(null, Map.of());
        }
        if (!(library instanceof Map<?, ?> entries)) {
            return new DocumentLibrary("library must be an object", Map.of());
        }
        Map<String, Drawing> drawings = new HashMap<>();
        for (Map.Entry<?, ?> entry : entries.entrySet()) {
            String key = (String) entry.getKey();
            if (!key.matches("[0-9a-f]{64}")) {
                return new DocumentLibrary("A drawing in library has no valid key", Map.of());
            }
            try {
                drawings.put(key, drawing(entry.getValue()));
            } catch (IllegalArgumentException unreadable) {
                return new DocumentLibrary("Drawing " + key + " in library cannot be read: "
                        + unreadable.getMessage(), Map.of());
            }
        }
        return new DocumentLibrary(null, Map.copyOf(drawings));
    }

    private static Drawing drawing(Object value) {
        if (!(value instanceof Map<?, ?> drawing)) {
            throw new IllegalArgumentException("it must be an object");
        }
        if (!(drawing.get("name") instanceof String name) || name.length() > MAX_NAME) {
            throw new IllegalArgumentException("a name of at most " + MAX_NAME + " characters is needed");
        }
        double width = side(drawing.get("width"));
        double height = side(drawing.get("height"));
        if (!(drawing.get("shapes") instanceof List<?> shapes) || shapes.isEmpty()) {
            throw new IllegalArgumentException("shapes must be a list of at least one");
        }
        TreeSet<Integer> slots = new TreeSet<>();
        int length = 0;
        boolean inFrame = true;
        for (Object item : shapes) {
            if (!(item instanceof Map<?, ?> shape) || !(shape.get("d") instanceof String d)
                    || !("nonzero".equals(shape.get("rule")) || "evenodd".equals(shape.get("rule")))) {
                throw new IllegalArgumentException("a shape needs its outline and its rule");
            }
            if (!(shape.get("slot") instanceof Number slot) || slot.doubleValue() != slot.intValue()
                    || slot.intValue() < 0 || slot.intValue() >= LibraryDrawing.MAX_COLOURS) {
                throw new IllegalArgumentException("a slot is 0 to " + (LibraryDrawing.MAX_COLOURS - 1));
            }
            slots.add(slot.intValue());
            length += d.length();
            // Before the outline is read: a long one is refused, not worked through.
            if (length > LibraryDrawing.MAX_PATH_LENGTH) {
                throw new IllegalArgumentException("its outlines are longer than " + LibraryDrawing.MAX_PATH_LENGTH
                        + " characters");
            }
            LibraryPath.Bounds bounds = LibraryPath.bounds(d);
            inFrame &= bounds.minX() >= -FRAME_TOLERANCE && bounds.minY() >= -FRAME_TOLERANCE
                    && bounds.maxX() <= width + FRAME_TOLERANCE && bounds.maxY() <= height + FRAME_TOLERANCE;
        }
        if (slots.last() != slots.size() - 1) {
            throw new IllegalArgumentException("slots leave out a number");
        }
        return new Drawing(slots.size(), inFrame);
    }

    private static double side(Object value) {
        if (!(value instanceof Number number) || !(number.doubleValue() > 0)
                || number.doubleValue() > LibraryDrawing.LONG_SIDE) {
            throw new IllegalArgumentException("a side is over 0 and at most " + LibraryDrawing.LONG_SIDE);
        }
        return number.doubleValue();
    }
}
