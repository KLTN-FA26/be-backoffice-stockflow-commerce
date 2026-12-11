package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** Puts a vehicle in service, in maintenance or out of service (kltn-docs 09 BR-48). */
public record VehicleStatusRequest(@NotBlank @Pattern(regexp = "^(AVAILABLE|MAINTENANCE|INACTIVE)$") String status,
                                   @NotNull Long version) {
}
