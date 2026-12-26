package com.stockflow.product.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * One print area of a template: which, and its name. Where it lies follows from the model; it has no bleed and no safe
 * margin (kltn-docs 01 §4.10, owner decision 2026-12-01).
 */
@Schema(description = "A print area's name; position and shape are computed from the model")
public record PrintAreaRequest(
        @Schema(example = "BODY", description = "BODY (cup); FRONT, BACK, LEFT, RIGHT (bag); TOP, FRONT, BACK, LEFT, "
                + "RIGHT, BOTTOM (box)")
        @NotBlank(message = "printAreas[].code is required")
        String code,

        @Schema(example = "Thân ly")
        @NotBlank(message = "printAreas[].name is required")
        @Size(max = 255)
        String name
) {
}
