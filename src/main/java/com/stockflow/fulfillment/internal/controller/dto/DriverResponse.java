package com.stockflow.fulfillment.internal.controller.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One driver profile, with the account's names and the warehouse's so a list needs neither. {@code userActive} is the
 * account's status (a locked or disabled account cannot sign in); {@code warehouseMismatch} says the System Admin has
 * since taken the profile's warehouse off the account ("Lệch kho"): such a driver is not put on a load;
 * {@code assignedWarehouseIds} are the account's warehouses, the only ones a transfer may send the profile to.
 */
public record DriverResponse(UUID driverId, UUID userId, String username, String fullName, boolean userActive,
                             UUID warehouseId, String warehouseCode, String warehouseName, boolean warehouseMismatch,
                             List<UUID> assignedWarehouseIds, String licenseClass, String phone, String status,
                             String note, long version, Instant createdAt, Instant lastModifiedAt) {
}
