package com.stockflow.order.internal.controller.dto;

import com.stockflow.design.api.DesignPrint;
import com.stockflow.design.api.SkuDesign;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * What a line's design is printed with, beside the SKU on a quote, an order or a production order (design-3d-print
 * plan §5.2, task 3.1). Descriptive only: quotes never price by colour (owner decision 2026-12-13), so nothing here is a
 * price or feeds one - Sales read why a price was raised, the coordinator what to tell the producer.
 */
@Schema(name = "LinePrint", description = "The print method, layout and confirmed colours of the line's approved "
        + "design; descriptive only, never priced. Null when the design has no print facts")
public record LinePrintResponse(
        @Schema(example = "PAD_PRINT") String methodCode,
        @Schema(description = "The method's display name now; the code when the method left the catalogue")
        String methodName,
        @Schema(allowableValues = {"ONE_SIDE", "TWO_SIDES", "FULL_WRAP"}) String layout,
        @Schema(description = "Colours the Production Coordinator confirmed at approval", example = "3")
        int colourCount,
        @Schema(description = "Plates or screens those colours take, white and underbase included", example = "4")
        int plateCount) {

    /** The compact facts of {@code print}; null in, null out. */
    public static LinePrintResponse of(DesignPrint print) {
        return print == null ? null : new LinePrintResponse(print.methodCode(), print.methodName(), print.layout(),
                print.colourCount(), print.plateCount());
    }

    /** The print facts of the design a SKU was made to; null for a SKU with no design, or a design with none. */
    public static LinePrintResponse of(SkuDesign design) {
        return design == null ? null : of(design.print());
    }
}
