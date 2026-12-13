package com.stockflow.product.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * One cell of a print method's matrix: the method prints this layout on this product type, with these values.
 * {@code maxColours}, the frame and the seam are as sent (null: the method's colours, no frame, no seam); a margin or
 * the bleed left out keeps the cell's stored value, or 0 on a new cell.
 */
@Schema(description = "A matrix cell: (print product type, layout) the method prints, with its geometry")
public record PrintCellRequest(
        UUID printProductTypeId,
        @Schema(example = "ONE_SIDE", description = "ONE_SIDE, TWO_SIDES or FULL_WRAP")
        String printLayout,
        @Schema(description = "Colours here, at most the method's; null = the method's")
        Integer maxColours,
        @Schema(description = "A cup's ONE_SIDE frame, mm; both or neither")
        BigDecimal frameWidthMm,
        BigDecimal frameHeightMm,
        @Schema(description = "A cup's FULL_WRAP seam: GAP, OVERLAP or GLUE")
        String seamMode,
        @Schema(description = "The gap or overlap, mm")
        BigDecimal seamGapMm,
        BigDecimal safeTopMm,
        BigDecimal safeBottomMm,
        BigDecimal safeSideMm,
        BigDecimal bleedMm
) {
}
