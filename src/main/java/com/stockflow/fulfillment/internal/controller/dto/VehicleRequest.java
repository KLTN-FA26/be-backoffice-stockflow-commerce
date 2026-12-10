package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;

/**
 * Declares one of the company's vehicles at a warehouse (kltn-docs 09 BR-48).
 *
 * @param plate         as written on the vehicle, e.g. "29C-123.45"; unique on its letters and digits
 * @param vehicleTypeId a truck or pickup type of the catalogue, ACTIVE
 * @param warehouseId   the warehouse that keeps it, one of the caller's
 * @param status        AVAILABLE (default), MAINTENANCE or INACTIVE
 */
public record VehicleRequest(@NotBlank @Size(max = 20) String plate,
                             @NotNull UUID vehicleTypeId,
                             @NotNull UUID warehouseId,
                             @Pattern(regexp = "^(AVAILABLE|MAINTENANCE|INACTIVE)$") String status,
                             @Size(max = 500) String note) {
}
