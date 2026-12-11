package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** Why the trip loses its vehicle and driver (09 BR-49: required), and its version as the dispatcher saw it. */
public record UnassignmentRequest(@NotBlank @Size(max = 500) String reason, @NotNull Long version) {
}
