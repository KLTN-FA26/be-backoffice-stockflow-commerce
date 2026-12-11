package com.stockflow.fulfillment.internal.controller.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * One entry of a driver profile's log, the profile as it stood after the change. {@code kind} CREATED, UPDATED,
 * STATUS or TRANSFERRED; {@code fromWarehouse*} on a transfer only; {@code reason} on a transfer and a status change.
 */
public record DriverChangeResponse(UUID changeId, String kind, UUID warehouseId, String warehouseCode,
                                   UUID fromWarehouseId, String fromWarehouseCode, String licenseClass, String phone,
                                   String status, String note, String reason, String changedBy, Instant changedAt) {
}
