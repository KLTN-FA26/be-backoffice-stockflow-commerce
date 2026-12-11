package com.stockflow.fulfillment.internal.controller.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * One entry of a vehicle's log, the vehicle as it stood after the change. {@code kind} CREATED, UPDATED, STATUS or
 * TRANSFERRED; {@code fromWarehouse*} and {@code reason} on a transfer only.
 */
public record VehicleChangeResponse(UUID changeId, String kind, String plate, UUID vehicleTypeId,
                                    String vehicleTypeCode, UUID warehouseId, String warehouseCode,
                                    UUID fromWarehouseId, String fromWarehouseCode, String status, String note,
                                    String reason, String changedBy, Instant changedAt) {
}
