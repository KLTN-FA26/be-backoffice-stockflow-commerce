package com.stockflow.fulfillment.internal.controller.dto;

import java.time.Instant;
import java.util.UUID;

/** One of the company's vehicles, with the names of its type and warehouse so a list needs neither catalogue. */
public record VehicleResponse(UUID vehicleId, String plate, UUID vehicleTypeId, String vehicleTypeCode,
                              String vehicleTypeName, String vehicleTypeKind, UUID warehouseId, String warehouseCode,
                              String warehouseName, String status, String note, long version, Instant createdAt,
                              Instant lastModifiedAt) {
}
