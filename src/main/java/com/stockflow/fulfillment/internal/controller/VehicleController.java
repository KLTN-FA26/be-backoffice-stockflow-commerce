package com.stockflow.fulfillment.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.fulfillment.internal.controller.dto.VehicleChangeResponse;
import com.stockflow.fulfillment.internal.controller.dto.VehicleFleetRowResponse;
import com.stockflow.fulfillment.internal.controller.dto.VehicleRequest;
import com.stockflow.fulfillment.internal.controller.dto.VehicleResponse;
import com.stockflow.fulfillment.internal.controller.dto.VehicleStatusRequest;
import com.stockflow.fulfillment.internal.controller.dto.VehicleTransferRequest;
import com.stockflow.fulfillment.internal.controller.dto.VehicleUpdateRequest;
import com.stockflow.fulfillment.internal.service.Vehicles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The company's own vehicles by warehouse (kltn-docs 09 BR-48; open-questions XR-1). {@code fulfillment-vehicles:READ}
 * to list them and see which warehouse has which; {@code :UPDATE} to declare, change and move them. A
 * warehouse-bound caller works on the vehicles of its own warehouses only. There is no delete: a vehicle out of
 * service is INACTIVE, and its log stays.
 */
@RestController
@RequestMapping("/api/v1/fulfillment/vehicles")
@Tag(name = "Fulfillment - vehicles")
class VehicleController {

    private final Vehicles vehicles;
    private final VehicleWebMapper mapper;

    VehicleController(Vehicles vehicles, VehicleWebMapper mapper) {
        this.vehicles = vehicles;
        this.mapper = mapper;
    }

    @GetMapping
    @Operation(summary = "Vehicles, changed last first (paged); filter by warehouse, vehicle type, status "
            + "(AVAILABLE / MAINTENANCE / INACTIVE), search in the plate")
    @RequiresPermission(resource = FulfillmentResources.VEHICLES, action = Action.READ)
    public ApiResponse<PageResponse<VehicleResponse>> list(@RequestParam(required = false) UUID warehouseId,
            @RequestParam(required = false) UUID vehicleTypeId, @RequestParam(required = false) String status,
            @RequestParam(required = false) String search, @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size, @RequestParam(required = false) String sort) {
        return ApiResponse.ok(vehicles.list(warehouseId, vehicleTypeId, status, search, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size, sort).map(mapper::toResponse));
    }

    @GetMapping("/fleet")
    @Operation(summary = "How many vehicles of each type every warehouse has, by status (of one warehouse with "
            + "warehouseId)")
    @RequiresPermission(resource = FulfillmentResources.VEHICLES, action = Action.READ)
    public ApiResponse<List<VehicleFleetRowResponse>> fleet(@RequestParam(required = false) UUID warehouseId) {
        return ApiResponse.ok(vehicles.fleet(warehouseId).stream().map(mapper::toResponse).toList());
    }

    @GetMapping("/{vehicleId}")
    @Operation(summary = "One vehicle; 404 VEHICLE_NOT_FOUND")
    @RequiresPermission(resource = FulfillmentResources.VEHICLES, action = Action.READ)
    public ApiResponse<VehicleResponse> get(@PathVariable UUID vehicleId) {
        return ApiResponse.ok(mapper.toResponse(vehicles.get(vehicleId)));
    }

    @GetMapping("/{vehicleId}/changes")
    @Operation(summary = "The vehicle's log, newest first: declared, changed, status, transferred")
    @RequiresPermission(resource = FulfillmentResources.VEHICLES, action = Action.READ)
    public ApiResponse<List<VehicleChangeResponse>> changes(@PathVariable UUID vehicleId) {
        return ApiResponse.ok(vehicles.history(vehicleId).stream().map(mapper::toResponse).toList());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Declare a vehicle at a warehouse; 409 VEHICLE_PLATE_TAKEN, VEHICLE_TYPE_INACTIVE")
    @RequiresPermission(resource = FulfillmentResources.VEHICLES, action = Action.UPDATE)
    @Auditable(action = AuditAction.CREATE, resourceType = "vehicle", resourceId = "#result?.data()?.vehicleId()")
    public ApiResponse<VehicleResponse> create(@Valid @RequestBody VehicleRequest request,
                                               @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(vehicles.create(mapper.toCommand(request), actor)));
    }

    @PutMapping("/{vehicleId}")
    @Operation(summary = "Change a vehicle's plate, type, status and note (send the version read); 404 "
            + "VEHICLE_NOT_FOUND, 409 VEHICLE_PLATE_TAKEN, OPTIMISTIC_LOCK")
    @RequiresPermission(resource = FulfillmentResources.VEHICLES, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "vehicle", resourceId = "#vehicleId")
    public ApiResponse<VehicleResponse> update(@PathVariable UUID vehicleId,
                                               @Valid @RequestBody VehicleUpdateRequest request,
                                               @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(vehicles.update(vehicleId, mapper.toCommand(request), actor)));
    }

    @PostMapping("/{vehicleId}/status")
    @Operation(summary = "Put a vehicle in service (AVAILABLE), in maintenance or out of service (INACTIVE)")
    @RequiresPermission(resource = FulfillmentResources.VEHICLES, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "vehicle", resourceId = "#vehicleId")
    public ApiResponse<VehicleResponse> status(@PathVariable UUID vehicleId,
                                               @Valid @RequestBody VehicleStatusRequest request,
                                               @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(vehicles.changeStatus(vehicleId, request.status(),
                request.version(), actor)));
    }

    @PostMapping("/{vehicleId}/transfer")
    @Operation(summary = "Move a vehicle to another warehouse at once, with a reason; the destination's managers "
            + "are told")
    @RequiresPermission(resource = FulfillmentResources.VEHICLES, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "vehicle", resourceId = "#vehicleId")
    public ApiResponse<VehicleResponse> transfer(@PathVariable UUID vehicleId,
                                                 @Valid @RequestBody VehicleTransferRequest request,
                                                 @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(vehicles.transfer(vehicleId, request.toWarehouseId(),
                request.reason(), request.version(), actor)));
    }
}
