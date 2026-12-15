package com.stockflow.product.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

/** A variant put in a print product type by hand. */
@Schema(description = "The type a variant is put in by hand")
public record PrintVariantTypeRequest(
        @NotNull(message = "printProductTypeId is required")
        UUID printProductTypeId,
        @Schema(description = "The version of the manual choice read; left out when there was none")
        Long version,
        @Schema(description = "Why, kept in the history; at most 500 characters")
        String note
) {
}
