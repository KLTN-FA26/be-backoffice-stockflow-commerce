package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;

/**
 * Changes a vehicle as a full replace: a note left out is cleared, a status left out is kept. The warehouse is not
 * changed here: {@code warehouseId} is optional and, if sent, must be the current one (use the transfer).
 *
 * @param version required: the version read (optimistic lock)
 */
public record VehicleUpdateRequest(@NotBlank @Size(max = 20) String plate,
                                   @NotNull UUID vehicleTypeId,
                                   UUID warehouseId,
                                   @Pattern(regexp = "^(AVAILABLE|MAINTENANCE|INACTIVE)$") String status,
                                   @Size(max = 500) String note,
                                   @NotNull Long version) {
}
