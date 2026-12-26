package com.stockflow.order.internal.controller.dto;

import com.stockflow.design.api.DesignPrint;
import com.stockflow.design.api.SkuDesign;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * What a line's design is printed with, beside the SKU on a quote, an order or a production order (design-3d-print
 * plan §5.2, task 3.1). Descriptive only: quotes never price by colour or by method (owner decisions 2026-12-13,
 * 2026-12-14), so nothing here is a price or feeds one - Sales read why a price was raised, the coordinator what to
 * print.
 *
 * <p>The minimum order quantity is the same: a line below it is flagged ({@code belowMinimum}), never refused and never
 * repriced - Sales talk to the customer. On a quote or an order line it is the
 * method's default; on a production order line it is what the line's warehouse states for the method, else the
 * method's, and the lead time comes with it there (the coordinator plans the printing, nobody else does).</p>
 */
@Schema(name = "LinePrint", description = "The print method, layout and confirmed colours of the line's approved "
        + "design, with the method's minimum order quantity; descriptive only, never priced or enforced. Null when the "
        + "design has no print facts")
public record LinePrintResponse(
        @Schema(example = "PAD_PRINT") String methodCode,
        @Schema(description = "The method's display name now; the code when the method left the catalogue")
        String methodName,
        @Schema(allowableValues = {"ONE_SIDE", "TWO_SIDES", "FULL_WRAP"}) String layout,
        @Schema(description = "Colours the Production Coordinator confirmed at approval", example = "3")
        int colourCount,
        @Schema(description = "Plates or screens those colours take, white and underbase included", example = "4")
        int plateCount,
        @Schema(description = "Pieces: the method's minimum order quantity (on a production order line, the "
                + "warehouse's own, else the method's); null when none is declared", example = "1000")
        Integer minOrderQuantity,
        @Schema(description = "Production order lines only: working days the warehouse (else the method) states; "
                + "null elsewhere and when none is declared", example = "5")
        Integer leadTimeDays,
        @Schema(description = "Whether the line's pieces (cartons x pieces per carton) are fewer than "
                + "minOrderQuantity; null when no minimum is declared. A warning, never a refusal")
        Boolean belowMinimum,
        @Schema(description = "The kind of product the design is on, which decides the faces a layout prints; null "
                + "when the design's snapshot has no template", example = "parametric-box")
        String modelKind) {

    /**
     * The compact facts of {@code print} with the method's default minimum against {@code units}; null in, null out.
     *
     * @param units the line's pieces, or null when unknown (then {@code belowMinimum} is null too)
     */
    public static LinePrintResponse of(DesignPrint print, Integer units) {
        return print == null ? null : of(print, units, print.minOrderQuantity(), null);
    }

    /** The print facts of the design a SKU was made to; null for a SKU with no design, or a design with none. */
    public static LinePrintResponse of(SkuDesign design, Integer units) {
        return design == null ? null : of(design.print(), units);
    }

    /**
     * The facts of {@code print} with the figures a warehouse works to (its own for the method, else the method's,
     * worked out by the caller); null in, null out.
     */
    public static LinePrintResponse of(DesignPrint print, Integer units, Integer minOrderQuantity,
                                       Integer leadTimeDays) {
        if (print == null) {
            return null;
        }
        return new LinePrintResponse(print.methodCode(), print.methodName(), print.layout(), print.colourCount(),
                print.plateCount(), minOrderQuantity, leadTimeDays, belowMinimum(units, minOrderQuantity),
                print.modelKind());
    }

    /** A line's pieces: its cartons times the pieces in one when both are known, else {@code units}. */
    public static Integer unitsOf(Integer cartons, Integer unitsPerCarton, Integer units) {
        return cartons != null && unitsPerCarton != null ? cartons * unitsPerCarton : units;
    }

    private static Boolean belowMinimum(Integer units, Integer minimum) {
        return units == null || minimum == null ? null : units < minimum;
    }
}
