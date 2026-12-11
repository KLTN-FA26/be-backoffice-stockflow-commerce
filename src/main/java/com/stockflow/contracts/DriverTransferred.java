package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by the <b>fulfillment</b> module when a warehouse manager moves a driver's profile to another warehouse
 * (kltn-docs 09 BR-48; owner decision 11/12/2026, impl-giao-p1-q5: as for a vehicle - one step, a reason required, the
 * destination told). The <b>notification</b> module tells the warehouse managers of the destination in the in-app inbox.
 * The driver is named by the account ({@code userId}), whose name the listener reads; the reason the manager typed is not
 * carried (events carry facts, not typed text): it is in the profile's log, under {@code changeId}. See
 * {@code package-info.java} for the rules on changing this contract.
 *
 * @param driverProfileId the profile moved
 * @param userId          the driver's staff account
 * @param fromWarehouseId the warehouse that kept the profile until now
 * @param toWarehouseId   the warehouse that keeps it from now on
 * @param changeId        the profile's log entry of the move, which holds the reason
 */
public record DriverTransferred(UUID eventId, UUID driverProfileId, UUID userId, UUID fromWarehouseId,
                                UUID toWarehouseId, UUID changeId, Instant transferredAt) {
}
