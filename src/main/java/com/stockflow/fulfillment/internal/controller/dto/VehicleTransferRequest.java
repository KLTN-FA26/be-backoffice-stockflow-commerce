package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;

/**
 * Moves a vehicle to another warehouse in one step (owner decision 10/12/2026): it belongs to the destination at once
 * and keeps its status; the destination's warehouse managers are told.
 *
 * @param toWarehouseId an active warehouse other than the vehicle's
 * @param reason        why, kept in the vehicle's log
 */
public record VehicleTransferRequest(@NotNull UUID toWarehouseId,
                                     @NotBlank @Size(max = 500) String reason,
                                     @NotNull Long version) {
}
