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
import com.stockflow.fulfillment.internal.controller.dto.DriverCandidateResponse;
import com.stockflow.fulfillment.internal.controller.dto.DriverChangeResponse;
import com.stockflow.fulfillment.internal.controller.dto.DriverProfileRequest;
import com.stockflow.fulfillment.internal.controller.dto.DriverResponse;
import com.stockflow.fulfillment.internal.controller.dto.DriverStatusRequest;
import com.stockflow.fulfillment.internal.controller.dto.DriverTransferRequest;
import com.stockflow.fulfillment.internal.controller.dto.DriverUpdateRequest;
import com.stockflow.fulfillment.internal.service.Drivers;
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
 * The driver profiles by warehouse (kltn-docs 09 BR-48; open-questions XR-1; owner decisions 11/12/2026).
 * {@code fulfillment-drivers:READ} to list them and read their log; {@code :UPDATE} to give a DRIVER account a profile,
 * change, stop and move it. A warehouse-bound caller works on the profiles of its own warehouses only. There is no
 * delete: a driver who left is INACTIVE (and the System Admin disables the account), and the log stays.
 */
@RestController
@RequestMapping("/api/v1/fulfillment/drivers")
@Tag(name = "Fulfillment - drivers")
class DriverController {

    private final Drivers drivers;
    private final DriverWebMapper mapper;

    DriverController(Drivers drivers, DriverWebMapper mapper) {
        this.drivers = drivers;
        this.mapper = mapper;
    }

    @GetMapping
    @Operation(summary = "Driver profiles, changed last first (paged); filter by warehouse, status (ACTIVE / INACTIVE), "
            + "licence class, search in the full name, username and phone")
    @RequiresPermission(resource = FulfillmentResources.DRIVERS, action = Action.READ)
    public ApiResponse<PageResponse<DriverResponse>> list(@RequestParam(required = false) UUID warehouseId,
            @RequestParam(required = false) String status, @RequestParam(required = false) String licenseClass,
            @RequestParam(required = false) String search, @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size, @RequestParam(required = false) String sort) {
        return ApiResponse.ok(drivers.list(warehouseId, status, licenseClass, search, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size, sort).map(mapper::toResponse));
    }

    @GetMapping("/candidates")
    @Operation(summary = "The active driver accounts assigned to the warehouse that have no profile yet")
    @RequiresPermission(resource = FulfillmentResources.DRIVERS, action = Action.UPDATE)
    public ApiResponse<List<DriverCandidateResponse>> candidates(@RequestParam UUID warehouseId) {
        return ApiResponse.ok(drivers.candidates(warehouseId).stream().map(mapper::toResponse).toList());
    }

    @GetMapping("/{driverId}")
    @Operation(summary = "One driver profile; 404 DRIVER_NOT_FOUND")
    @RequiresPermission(resource = FulfillmentResources.DRIVERS, action = Action.READ)
    public ApiResponse<DriverResponse> get(@PathVariable UUID driverId) {
        return ApiResponse.ok(mapper.toResponse(drivers.get(driverId)));
    }

    @GetMapping("/{driverId}/changes")
    @Operation(summary = "The profile's log, newest first: created, changed, status, transferred")
    @RequiresPermission(resource = FulfillmentResources.DRIVERS, action = Action.READ)
    public ApiResponse<List<DriverChangeResponse>> changes(@PathVariable UUID driverId) {
        return ApiResponse.ok(drivers.history(driverId).stream().map(mapper::toResponse).toList());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Give a driver account a profile at a warehouse; 409 DRIVER_USER_NOT_DRIVER, "
            + "DRIVER_WAREHOUSE_NOT_ASSIGNED, DRIVER_PROFILE_EXISTS")
    @RequiresPermission(resource = FulfillmentResources.DRIVERS, action = Action.UPDATE)
    @Auditable(action = AuditAction.CREATE, resourceType = "driver", resourceId = "#result?.data()?.driverId()")
    public ApiResponse<DriverResponse> create(@Valid @RequestBody DriverProfileRequest request,
                                              @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(drivers.create(mapper.toCommand(request), actor)));
    }

    @PutMapping("/{driverId}")
    @Operation(summary = "Change a profile's licence class, phone and note (send the version read); 404 "
            + "DRIVER_NOT_FOUND, 409 OPTIMISTIC_LOCK")
    @RequiresPermission(resource = FulfillmentResources.DRIVERS, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "driver", resourceId = "#driverId")
    public ApiResponse<DriverResponse> update(@PathVariable UUID driverId,
                                              @Valid @RequestBody DriverUpdateRequest request,
                                              @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(drivers.update(driverId, mapper.toCommand(request), actor)));
    }

    @PostMapping("/{driverId}/status")
    @Operation(summary = "Stop a driver (INACTIVE, with a reason) or put them back to work (ACTIVE)")
    @RequiresPermission(resource = FulfillmentResources.DRIVERS, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "driver", resourceId = "#driverId")
    public ApiResponse<DriverResponse> status(@PathVariable UUID driverId,
                                              @Valid @RequestBody DriverStatusRequest request,
                                              @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(drivers.changeStatus(driverId, request.status(), request.reason(),
                request.version(), actor)));
    }

    @PostMapping("/{driverId}/transfer")
    @Operation(summary = "Move a profile to another warehouse of the driver's account at once, with a reason; the "
            + "destination's managers are told; 409 DRIVER_TRANSFER_SAME_WAREHOUSE, DRIVER_WAREHOUSE_NOT_ASSIGNED")
    @RequiresPermission(resource = FulfillmentResources.DRIVERS, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "driver", resourceId = "#driverId")
    public ApiResponse<DriverResponse> transfer(@PathVariable UUID driverId,
                                                @Valid @RequestBody DriverTransferRequest request,
                                                @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(drivers.transfer(driverId, request.toWarehouseId(),
                request.reason(), request.version(), actor)));
    }
}
