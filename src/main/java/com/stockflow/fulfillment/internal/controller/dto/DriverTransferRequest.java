package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;

/**
 * Moves a driver profile to another warehouse in one step (owner decision 11/12/2026, q5, as for a vehicle): it belongs
 * to the destination at once and keeps its status; the destination's warehouse managers are told.
 *
 * @param toWarehouseId a warehouse the driver's account is assigned to, other than the profile's
 * @param reason        why, kept in the profile's log
 */
public record DriverTransferRequest(@NotNull UUID toWarehouseId,
                                    @NotBlank @Size(max = 500) String reason,
                                    @NotNull Long version) {
}
