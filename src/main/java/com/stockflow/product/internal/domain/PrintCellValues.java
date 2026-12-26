package com.stockflow.product.internal.domain;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * The values a matrix cell declares and a variant exception may override: the colour limit and the geometry of
 * printing one product type in one layout. Every field may be null - on a cell, "the method's" for the colours and
 * "not this shape's" for the geometry; on an exception, "the cell's".
 *
 * <p>The constructor states the ranges both tables check ({@code ck_print_method_rules_max_colours, _frame, _seam,
 * _safe} and {@code ck_print_variant_rules_values}). Whether the geometry is the one a shape and layout need - a frame
 * for a cup on one or two sides, a seam for a cup all round, neither for a bag or a box - is {@link #geometryProblem}:
 * a cell must have it ({@link PrintMethodRule}), an exception cannot know (its variant's type may change), so the
 * effective rule asks it of the merged values and drops an incomplete cell as {@code INCOMPLETE}.</p>
 */
public record PrintCellValues(Integer maxColours, BigDecimal frameWidthMm, BigDecimal frameHeightMm,
                              SeamMode seamMode, BigDecimal seamGapMm, BigDecimal safeTopMm,
                              BigDecimal safeBottomMm, BigDecimal safeSideMm, BigDecimal bleedMm) {

    /** No value: an exception that switches a cell off, or one that overrides nothing. */
    public static final PrintCellValues NONE = new PrintCellValues(null, null, null, null, null, null, null, null,
            null);

    public PrintCellValues {
        PrintRules.requireColours(maxColours, "maxColours");
        frameWidthMm = PrintRules.requireSize(frameWidthMm, "frameWidthMm", false, PrintRules.MAX_MM);
        frameHeightMm = PrintRules.requireSize(frameHeightMm, "frameHeightMm", false, PrintRules.MAX_MM);
        seamGapMm = PrintRules.requireSize(seamGapMm, "seamGapMm", true, PrintRules.MAX_MM);
        if (seamMode != null && seamGapMm == null) {
            throw PrintRules.invalidTogether("SeamNeedsGap", "A seam needs its width", "seamMode", "seamGapMm");
        }
        // A gap of 0 is no gap: the ends would touch, which is an overlap of 0, not a gap.
        if (seamMode == SeamMode.GAP && seamGapMm.signum() == 0) {
            throw PrintRules.invalid("seamGapMm", "Range", "A gap seam leaves more than 0 mm unprinted");
        }
        safeTopMm = PrintRules.requireSize(safeTopMm, "safeTopMm", true, PrintRules.MAX_MM);
        safeBottomMm = PrintRules.requireSize(safeBottomMm, "safeBottomMm", true, PrintRules.MAX_MM);
        safeSideMm = PrintRules.requireSize(safeSideMm, "safeSideMm", true, PrintRules.MAX_MM);
        bleedMm = PrintRules.requireSize(bleedMm, "bleedMm", true, PrintRules.MAX_MM);
    }

    /** Whether nothing is declared ({@code ck_print_variant_rules_off} asks it of a cell switched off). */
    public boolean isEmpty() {
        return equals(NONE);
    }

    /**
     * These values with {@code override}'s where it has one: an exception over its cell, field by field
     * ({@code COALESCE(x.field, r.field)} of the effective rule).
     */
    public PrintCellValues overriddenBy(PrintCellValues override) {
        return new PrintCellValues(
                pick(override.maxColours, maxColours), pick(override.frameWidthMm, frameWidthMm),
                pick(override.frameHeightMm, frameHeightMm), pick(override.seamMode, seamMode),
                pick(override.seamGapMm, seamGapMm), pick(override.safeTopMm, safeTopMm),
                pick(override.safeBottomMm, safeBottomMm), pick(override.safeSideMm, safeSideMm),
                pick(override.bleedMm, bleedMm));
    }

    /**
     * Why these values cannot print {@code shape} in {@code layout}, or empty when they can: a cup on one or two sides
     * prints in frames of a declared width, a cup all round meets itself at a declared seam, a bag and a box have
     * neither, and a frame height is a cup's only ({@code ck_print_method_rules_frame}, {@code _seam}).
     */
    public Optional<String> geometryProblem(PrintShape shape, PrintLayout layout) {
        return problem(shape, layout).map(GeometryProblem::reason);
    }

    /** {@link #geometryProblem} with the field at fault, for a report that points at the input to fix. */
    public Optional<com.stockflow.common.api.FieldError> geometryError(PrintShape shape, PrintLayout layout) {
        return problem(shape, layout)
                .map(p -> new com.stockflow.common.api.FieldError(p.field(), p.reason(), "Geometry"));
    }

    public boolean isCompleteFor(PrintShape shape, PrintLayout layout) {
        return problem(shape, layout).isEmpty();
    }

    /** The geometry a matrix cell must have; refused with the field at fault. */
    public void requireCompleteFor(PrintShape shape, PrintLayout layout) {
        problem(shape, layout).ifPresent(problem -> {
            throw PrintRules.invalid(problem.field(), "Geometry", problem.reason());
        });
    }

    private Optional<GeometryProblem> problem(PrintShape shape, PrintLayout layout) {
        boolean framed = shape == PrintShape.CUP && layout != PrintLayout.FULL_WRAP;
        boolean seamed = shape == PrintShape.CUP && layout == PrintLayout.FULL_WRAP;
        if (framed && frameWidthMm == null) {
            return GeometryProblem.of("frameWidthMm", "A cup printed on " + side(layout) + " needs a frame width");
        }
        if (!framed && frameWidthMm != null) {
            return GeometryProblem.of("frameWidthMm", "Only a cup printed on one or two sides has a frame");
        }
        if (frameHeightMm != null && shape != PrintShape.CUP) {
            return GeometryProblem.of("frameHeightMm", "Only a cup has a frame height");
        }
        if (seamed && seamMode == null) {
            return GeometryProblem.of("seamMode", "A cup printed all round needs a seam");
        }
        if (!seamed && (seamMode != null || seamGapMm != null)) {
            return GeometryProblem.of("seamMode", "Only a cup printed all round has a seam");
        }
        return Optional.empty();
    }

    private record GeometryProblem(String field, String reason) {
        static Optional<GeometryProblem> of(String field, String reason) {
            return Optional.of(new GeometryProblem(field, reason));
        }
    }

    /**
     * The frames fit the printable band of a particular template ({@code [J]} of c4, which the database cannot see:
     * it depends on each model's geometry). One frame is at most the band's circumference, each of two at most half of
     * it; a frame is at most as tall as the band.
     *
     * @param bandCircumferenceMm the band's circumference where the frames sit (the median, for a tapered cup)
     * @param bandHeightMm        the band's height on the model
     */
    public Optional<String> bandProblem(PrintLayout layout, double bandCircumferenceMm, double bandHeightMm) {
        return bandError(layout, bandCircumferenceMm, bandHeightMm).map(com.stockflow.common.api.FieldError::message);
    }

    /** {@link #bandProblem} with the field at fault, for a report that points at the input to fix. */
    public Optional<com.stockflow.common.api.FieldError> bandError(PrintLayout layout, double bandCircumferenceMm,
                                                                   double bandHeightMm) {
        if (frameWidthMm != null && layout != PrintLayout.FULL_WRAP) {
            double room = layout == PrintLayout.TWO_SIDES ? bandCircumferenceMm / 2 : bandCircumferenceMm;
            if (frameWidthMm.doubleValue() > room) {
                return Optional.of(new com.stockflow.common.api.FieldError("frameWidthMm", "The frame is "
                        + frameWidthMm.toPlainString() + " mm wide; the band has room for "
                        + PrintConfigRules.mm(room) + " mm per side", "Band"));
            }
        }
        if (frameHeightMm != null && frameHeightMm.doubleValue() > bandHeightMm) {
            return Optional.of(new com.stockflow.common.api.FieldError("frameHeightMm", "The frame is "
                    + frameHeightMm.toPlainString() + " mm tall; the band is " + PrintConfigRules.mm(bandHeightMm)
                    + " mm", "Band"));
        }
        return Optional.empty();
    }

    private static String side(PrintLayout layout) {
        return layout == PrintLayout.ONE_SIDE ? "one side" : "two sides";
    }

    private static <T> T pick(T preferred, T fallback) {
        return preferred != null ? preferred : fallback;
    }
}
