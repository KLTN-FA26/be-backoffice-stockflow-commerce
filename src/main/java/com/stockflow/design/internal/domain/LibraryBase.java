package com.stockflow.design.internal.domain;

import java.util.Set;

/**
 * The plain shape a customer may put behind an element ("miếng lót", kltn-docs 12 §4.13), centred on it and sized from
 * its frame so that the frame always fits inside. The studio draws the same formulas ({@code engine/artwork/base.ts});
 * both sides test the same numbers.
 */
final class LibraryBase {

    static final Set<String> SHAPES = Set.of("circle", "ellipse", "square", "rounded", "hexagon", "seal");

    /** The room left round the frame. */
    private static final double MARGIN = 1.1;
    /** The seal's teeth stand this far outside its circle. */
    private static final double SEAL_TEETH = 1.08;

    private LibraryBase() {
    }

    record Size(double width, double height) {
    }

    /**
     * @param w the element's frame, millimetres
     * @throws IllegalArgumentException for a shape that is none of {@link #SHAPES}
     */
    static Size size(String shape, double w, double h) {
        double circle = MARGIN * Math.hypot(w, h);
        double square = MARGIN * Math.max(w, h);
        return switch (shape) {
            case "circle" -> new Size(circle, circle);
            case "ellipse" -> new Size(MARGIN * Math.sqrt(2) * w, MARGIN * Math.sqrt(2) * h);
            case "square", "rounded" -> new Size(square, square);
            case "hexagon" -> {
                // Two sides lie flat; a is the distance from the centre to a side.
                double a = Math.max(MARGIN * h / 2, MARGIN * (Math.sqrt(3) * w + h) / 4);
                yield new Size(4 * a / Math.sqrt(3), 2 * a);
            }
            case "seal" -> new Size(SEAL_TEETH * circle, SEAL_TEETH * circle);
            default -> throw new IllegalArgumentException("base");
        };
    }
}
