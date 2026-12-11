package com.stockflow.fulfillment.internal.controller.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * One assignment ({@code ASSIGN}: the vehicle and driver as copied onto the trip, the note) or unassignment
 * ({@code UNASSIGN}: the vehicle and driver let go, the reason) of a trip (kltn-docs 09 BR-49), newest first.
 */
public record LoadAssignmentResponse(UUID id, String action, UUID vehicleId, String vehiclePlate, UUID driverUserId,
                                     String driverName, String driverPhone, String note, String reason, UUID actedBy,
                                     String actedByName, Instant actedAt) {
}
