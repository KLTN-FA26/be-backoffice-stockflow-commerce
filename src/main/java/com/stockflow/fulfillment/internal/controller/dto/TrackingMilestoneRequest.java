package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * A milestone of the trip's journey the warehouse manager enters on the driver's behalf (kltn-docs 09 §4.5, BR-51,
 * BR-55; GT-16): the same rules as the driver's app. PICKED_UP and IN_TRANSIT are the milestones of before, read-only:
 * 400 VALIDATION_FAILED.
 *
 * @param milestone  DEPARTED (rời kho), ARRIVED (đã tới nơi, of {@code shipmentId}) or RETURNED (về kho: the trip
 *                   COMPLETED)
 * @param shipmentId required with ARRIVED: the shipment on the trip whose delivery point the vehicle reached
 * @param note       why it is entered for the driver (required, at most 500 characters)
 * @param version    the trip's version as the screen shows it
 */
public record TrackingMilestoneRequest(@NotBlank @Pattern(regexp = "^(DEPARTED|ARRIVED|RETURNED)$") String milestone,
                                       UUID shipmentId, @NotBlank @Size(max = 500) String note,
                                       @NotNull Long version) {
}
