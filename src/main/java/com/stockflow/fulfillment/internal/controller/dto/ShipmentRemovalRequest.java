package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * "Gỡ lô khỏi xe" (kltn-docs 09 BR-40; decision XUAT5-GOLO 04/12/2026): shipments taken off a booked vehicle before its
 * handover, without calling the vehicle off.
 *
 * @param expectedVersion the load's version on the screen (409 OPTIMISTIC_LOCK if it changed since)
 * @param shipmentIds     the shipments of the vehicle's manifest to take off, at most 50; not every one of them (400
 *                        VALIDATION_FAILED: cancel the booking or drop the vehicle from its plan instead)
 * @param note            optional: why
 */
public record ShipmentRemovalRequest(@NotNull Long expectedVersion,
                                     @NotEmpty @Size(max = 50) List<@NotNull UUID> shipmentIds,
                                     @Size(max = 500) String note) {
}
