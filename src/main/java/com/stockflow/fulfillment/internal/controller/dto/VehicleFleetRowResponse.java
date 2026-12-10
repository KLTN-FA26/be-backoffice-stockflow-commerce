package com.stockflow.fulfillment.internal.controller.dto;

import java.util.UUID;

/** How many vehicles of a type a warehouse has, by status ("kho nào có xe nào", kltn-docs 09 BR-48). */
public record VehicleFleetRowResponse(UUID warehouseId, String warehouseCode, String warehouseName,
                                      UUID vehicleTypeId, String vehicleTypeCode, String vehicleTypeName,
                                      String vehicleTypeKind, int available, int maintenance, int inactive) {
}
