package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** A transport incident cancelled by the warehouse manager (09 BR-53; contract P6): why, required. */
public record IncidentCancellationRequest(@NotBlank @Size(max = 500) String reason) {
}
