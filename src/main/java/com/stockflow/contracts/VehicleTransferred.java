package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by the <b>fulfillment</b> module when a warehouse manager moves one of the company's vehicles to another
 * warehouse (kltn-docs 09 BR-48; owner decisions 10/12/2026: one step, a reason required, the destination told). The
 * <b>notification</b> module tells the warehouse managers of the destination in the in-app inbox. The reason the
 * manager typed is not carried (events carry facts, not typed text): it is in the vehicle's log, under {@code changeId}. See
 * {@code package-info.java} for the rules on changing this contract.
 *
 * @param fromWarehouseId the warehouse that kept the vehicle until now
 * @param toWarehouseId   the warehouse that keeps it from now on
 * @param changeId        the vehicle's log entry of the move, which holds the reason
 */
public record VehicleTransferred(UUID eventId, UUID vehicleId, String plate, UUID fromWarehouseId,
                                 UUID toWarehouseId, UUID changeId, Instant transferredAt) {
}
