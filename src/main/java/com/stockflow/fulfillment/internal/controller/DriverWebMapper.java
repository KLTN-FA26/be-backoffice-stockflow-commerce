package com.stockflow.fulfillment.internal.controller;

import com.stockflow.fulfillment.internal.controller.dto.DriverCandidateResponse;
import com.stockflow.fulfillment.internal.controller.dto.DriverChangeResponse;
import com.stockflow.fulfillment.internal.controller.dto.DriverProfileRequest;
import com.stockflow.fulfillment.internal.controller.dto.DriverResponse;
import com.stockflow.fulfillment.internal.controller.dto.DriverUpdateRequest;
import com.stockflow.fulfillment.internal.service.Drivers;
import org.springframework.stereotype.Component;

/** Driver profiles to and from their wire format (kltn-docs 09 BR-48). */
@Component
class DriverWebMapper {

    DriverResponse toResponse(Drivers.DriverView d) {
        return new DriverResponse(d.id(), d.userId(), d.username(), d.fullName(), d.userActive(), d.warehouseId(),
                d.warehouseCode(), d.warehouseName(), d.warehouseMismatch(), d.assignedWarehouseIds(), d.licenseClass(), d.phone(), d.status(),
                d.note(), d.version(), d.createdAt(), d.lastModifiedAt());
    }

    DriverChangeResponse toResponse(Drivers.DriverChangeView c) {
        return new DriverChangeResponse(c.id(), c.kind(), c.warehouseId(), c.warehouseCode(), c.fromWarehouseId(),
                c.fromWarehouseCode(), c.licenseClass(), c.phone(), c.status(), c.note(), c.reason(), c.changedBy(),
                c.changedAt());
    }

    DriverCandidateResponse toResponse(Drivers.Candidate c) {
        return new DriverCandidateResponse(c.userId(), c.username(), c.fullName());
    }

    Drivers.SaveDriver toCommand(DriverProfileRequest r) {
        return new Drivers.SaveDriver(r.userId(), r.warehouseId(), r.licenseClass(), r.phone(), r.note(), null);
    }

    Drivers.SaveDriver toCommand(DriverUpdateRequest r) {
        return new Drivers.SaveDriver(null, null, r.licenseClass(), r.phone(), r.note(), r.version());
    }
}
