package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * A vehicle and a driver of the company for a trip (kltn-docs 09 §4.2 step 6, BR-42; XR-2): the vehicle's id, the
 * driver's account, an optional note and the trip's version as the dispatcher saw it.
 */
public record AssignmentRequest(@NotNull UUID vehicleId, @NotNull UUID driverUserId, @Size(max = 500) String note,
                                @NotNull Long version) {
}
