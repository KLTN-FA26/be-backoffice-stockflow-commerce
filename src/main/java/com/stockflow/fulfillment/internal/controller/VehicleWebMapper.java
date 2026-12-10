package com.stockflow.fulfillment.internal.controller;

import com.stockflow.fulfillment.internal.controller.dto.VehicleChangeResponse;
import com.stockflow.fulfillment.internal.controller.dto.VehicleFleetRowResponse;
import com.stockflow.fulfillment.internal.controller.dto.VehicleRequest;
import com.stockflow.fulfillment.internal.controller.dto.VehicleResponse;
import com.stockflow.fulfillment.internal.controller.dto.VehicleUpdateRequest;
import com.stockflow.fulfillment.internal.service.Vehicles;
import org.springframework.stereotype.Component;

/** Vehicles to and from their wire format (kltn-docs 09 BR-48). */
@Component
class VehicleWebMapper {

    VehicleResponse toResponse(Vehicles.VehicleView v) {
        return new VehicleResponse(v.id(), v.plate(), v.vehicleTypeId(), v.vehicleTypeCode(), v.vehicleTypeName(),
                v.vehicleTypeKind(), v.warehouseId(), v.warehouseCode(), v.warehouseName(), v.status(), v.note(),
                v.version(), v.createdAt(), v.lastModifiedAt());
    }

    VehicleChangeResponse toResponse(Vehicles.VehicleChangeView c) {
        return new VehicleChangeResponse(c.id(), c.kind(), c.plate(), c.vehicleTypeId(), c.vehicleTypeCode(),
                c.warehouseId(), c.warehouseCode(), c.fromWarehouseId(), c.fromWarehouseCode(), c.status(), c.note(),
                c.reason(), c.changedBy(), c.changedAt());
    }

    VehicleFleetRowResponse toResponse(Vehicles.FleetRow r) {
        return new VehicleFleetRowResponse(r.warehouseId(), r.warehouseCode(), r.warehouseName(), r.vehicleTypeId(),
                r.vehicleTypeCode(), r.vehicleTypeName(), r.vehicleTypeKind(), r.available(), r.maintenance(),
                r.inactive());
    }

    Vehicles.SaveVehicle toCommand(VehicleRequest r) {
        return new Vehicles.SaveVehicle(r.plate(), r.vehicleTypeId(), r.warehouseId(), r.status(), r.note(), null);
    }

    Vehicles.SaveVehicle toCommand(VehicleUpdateRequest r) {
        return new Vehicles.SaveVehicle(r.plate(), r.vehicleTypeId(), r.warehouseId(), r.status(), r.note(),
                r.version());
    }
}
