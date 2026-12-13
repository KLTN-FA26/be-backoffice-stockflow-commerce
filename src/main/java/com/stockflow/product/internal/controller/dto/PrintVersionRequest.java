package com.stockflow.product.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;

/** Switching a print method or a print product type on or off: the version read, and why. */
@Schema(description = "The version read and an optional note")
public record PrintVersionRequest(
        @NotNull(message = "version is required")
        Long version,
        @Schema(description = "Why, kept in the history; at most 500 characters")
        String note
) {
}
