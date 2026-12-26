package com.stockflow.product.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;

/**
 * The parametric model of a template, as the storefront's studio reads it: {@code kind} says which fields apply. A cup
 * takes the cone's sizes and band offsets, a bag its width, gusset, height, top fold and bottom margin, a box the
 * width, depth and height of its closed outside - all measured on the {@code .glb} (kltn-docs 01
 * §4.10, 2026-12-03); all lengths in millimetres. No
 * glue flap, no bottom fold: the printer builds the die-cut sheet (kltn-docs 01 §4.10, owner decision 2026-12-01).
 */
@Schema(description = "parametric-cup: topDiameterMm, bottomDiameterMm, heightMm, rimMm, bandTopOffsetMm, "
        + "bandBottomOffsetMm, material (paper-white | kraft | pet-clear). parametric-bag: widthMm, gussetMm, heightMm, "
        + "topFoldMm, bottomMarginMm, material (kraft-brown | kraft-white). parametric-box: widthMm, depthMm, "
        + "heightMm, material (kraft-white). A material is a print material of the model's shape: GET "
        + "/api/v1/print-materials.")
public record ProductModelRequest(
        @Schema(example = "parametric-cup")
        @NotBlank(message = "model.kind is required")
        String kind,
        Double topDiameterMm,
        Double bottomDiameterMm,
        Double heightMm,
        Double rimMm,
        Double bandTopOffsetMm,
        Double bandBottomOffsetMm,
        Double widthMm,
        Double gussetMm,
        Double topFoldMm,
        Double bottomMarginMm,
        Double depthMm,
        String material
) {
}
