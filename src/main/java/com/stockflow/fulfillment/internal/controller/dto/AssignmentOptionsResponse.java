package com.stockflow.fulfillment.internal.controller.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * What the assignment form offers for a trip (kltn-docs 09 BR-42, BR-49; XR-2).
 *
 * @param vehicleType the plan vehicle's type, cargo box (inside, mm) and payload, read-only - changed by "Đổi loại xe"
 *                    in the plan; null on a trip of no plan
 * @param vehicles    the vehicles of the trip's warehouse of that type and AVAILABLE, by plate
 * @param drivers     the drivers with an ACTIVE profile at the trip's warehouse, account active and still assigned to
 *                    it, by name
 */
public record AssignmentOptionsResponse(VehicleType vehicleType, List<VehicleOption> vehicles,
                                        List<DriverOption> drivers) {

    public record VehicleType(UUID typeId, String typeCode, String typeName, String kind, int boxLengthMm,
                              int boxWidthMm, int boxHeightMm, BigDecimal maxPayloadKg) {
    }

    /** {@code busyLoadId} / {@code busyLoadCode}: the other trip ASSIGNED or DISPATCHED holding it; null when free. */
    public record VehicleOption(UUID vehicleId, String plate, String status, UUID busyLoadId, String busyLoadCode) {
    }

    /** {@code busyLoadId} / {@code busyLoadCode}: the other trip ASSIGNED or DISPATCHED holding the driver. */
    public record DriverOption(UUID userId, String name, String phone, String licenseClass, UUID busyLoadId,
                               String busyLoadCode) {
    }
}
