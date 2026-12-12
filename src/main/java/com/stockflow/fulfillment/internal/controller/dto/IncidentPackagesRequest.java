package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/** A transport incident's cartons replaced (09 BR-53; contract P6): at least one, cartons of the trip. */
public record IncidentPackagesRequest(@NotNull @Size(min = 1, max = 500) List<UUID> packageIds) {
}
