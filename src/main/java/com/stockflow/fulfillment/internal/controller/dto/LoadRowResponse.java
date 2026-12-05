package com.stockflow.fulfillment.internal.controller.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One load in the list (G4-2a).
 *
 * @param shipmentCount shipments on its manifest; {@code packageCount} parcels scanned onto the vehicle (nothing scans
 *                      them any more, so it is 0 until the handover); {@code expectedPackageCount} the parcels the
 *                      vehicle carries - the plan's placements on the vehicle, the same number as the load detail's
 *                      {@code expectedPackageCount}, right before and after the handover
 * @param loadPlanId    its plan (SCRUM-392), the plan's code and the vehicle's seq; absent only on a load of the
 *                      parcel shipping that was removed
 * @param waybillNo     the waybill number the system made when the vehicle was booked
 * @param warehouseCode the code (prefix) of {@code warehouseId}, so the list needs no warehouse list; null only if
 *                      the warehouse is unknown
 * @param warehouseName the name of {@code warehouseId}; null only if the warehouse is unknown
 * @param orders        the orders on the load: each order whose shipment is on the manifest now, once, by order number
 *                      (a shipment taken off the load or cancelled is not counted); empty for a load with no shipment
 */
public record LoadRowResponse(UUID loadId, String code, UUID warehouseId, String status,
                              String vehiclePlate, String driverName, int shipmentCount,
                              int packageCount, int expectedPackageCount, Instant loadingStartedAt, Instant dispatchedAt,
                              long version, UUID loadPlanId, String loadPlanCode, Integer vehicleSeq,
                              String waybillNo, String warehouseCode, String warehouseName,
                              List<LoadOrderResponse> orders) {
}
