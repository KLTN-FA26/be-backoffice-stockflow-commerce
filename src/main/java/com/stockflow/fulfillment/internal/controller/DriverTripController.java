package com.stockflow.fulfillment.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.fulfillment.internal.controller.dto.DriverTripMilestoneRequest;
import com.stockflow.fulfillment.internal.service.DriverTrips;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * <b>"Chuyến của tôi"</b> on the mobile app: the driver's own trips and the journey milestones they tap (kltn-docs 09
 * §2 actor "Tài xế", §4.5, BR-51, BR-55; XR-3, XR-4; delivery round P4, owner decision q1). {@code driver-trips} is the
 * role DRIVER's alone (V20270330000300). Every call answers about the caller's trips only - a trip assigned to them,
 * ASSIGNED, DISPATCHED or COMPLETED; any other, another driver's or none, is 404 LOAD_NOT_FOUND - and carries no price,
 * stock or other order (09 §2). Each milestone answers with the trip as it then is.
 */
@RestController
@RequestMapping("/api/v1/driver/trips")
@Tag(name = "Driver - my trips", description = "The signed-in driver's trips and journey milestones")
@PermissionResource(code = FulfillmentResources.DRIVER_TRIPS, group = "Fulfillment", label = "My trips (driver app)",
        route = "/driver/trips", apiPath = "/api/v1/driver/trips",
        actions = {Action.VIEW_PAGE, Action.READ, Action.UPDATE})
class DriverTripController {

    private final DriverTrips trips;

    DriverTripController(DriverTrips trips) {
        this.trips = trips;
    }

    @GetMapping
    @Operation(summary = "The caller's trips: scope=current (default) those ASSIGNED or DISPATCHED, assigned last first; "
            + "scope=done those COMPLETED in the last 30 days, back last first. 400 VALIDATION_FAILED for another scope")
    @RequiresPermission(resource = FulfillmentResources.DRIVER_TRIPS, action = Action.READ)
    public ApiResponse<List<DriverTrips.DriverTripRow>> list(
            @RequestParam(required = false, defaultValue = "current") String scope,
            @AuthenticatedUser CurrentUser driver) {
        return ApiResponse.ok(trips.list(scope, driver));
    }

    @GetMapping("/{loadId}")
    @Operation(summary = "One of the caller's trips: code, status, version, vehicle, warehouse, journey times, what may "
            + "be tapped now (canDepart, canReturn, stops[].canArrive), the shipments keeping 'Về kho' back "
            + "(pendingShipmentCodes), the stops (shipment, order number, customer, delivery address, receiver and "
            + "phone, cartons per SKU with the product name) and the milestones. 404 LOAD_NOT_FOUND")
    @RequiresPermission(resource = FulfillmentResources.DRIVER_TRIPS, action = Action.READ)
    public ApiResponse<DriverTrips.DriverTripDetail> get(@PathVariable UUID loadId,
                                                         @AuthenticatedUser CurrentUser driver) {
        return ApiResponse.ok(trips.detail(loadId, driver));
    }

    @PostMapping("/{loadId}/departed")
    @Operation(summary = "'Rời kho' (09 §4.5, BR-51): the trip's DEPARTED milestone, now - the trip DISPATCHED (handed "
            + "over), once. 404 LOAD_NOT_FOUND; 409 TRACKING_MILESTONE_ALREADY_RECORDED (take it as recorded), "
            + "OPTIMISTIC_LOCK, TRACKING_MILESTONE_LOAD_NOT_DISPATCHED")
    @RequiresPermission(resource = FulfillmentResources.DRIVER_TRIPS, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "dispatch-load", resourceId = "#loadId",
            details = "{milestone: 'DEPARTED'}")
    public ApiResponse<DriverTrips.DriverTripDetail> departed(@PathVariable UUID loadId,
            @Valid @RequestBody DriverTripMilestoneRequest request, @AuthenticatedUser CurrentUser driver) {
        return ApiResponse.ok(trips.departed(loadId, request.version(), driver));
    }

    @PostMapping("/{loadId}/shipments/{shipmentId}/arrived")
    @Operation(summary = "'Đã tới nơi' (09 §4.5, BR-51): the ARRIVED milestone of one shipment on the trip, now - after "
            + "DEPARTED, while the shipment is still HANDED_OVER; once per shipment (no redelivery on the spot). 404 "
            + "LOAD_NOT_FOUND; 409 SHIPMENT_NOT_ON_TRIP, TRACKING_MILESTONE_ALREADY_RECORDED, OPTIMISTIC_LOCK, "
            + "TRACKING_MILESTONE_LOAD_NOT_DISPATCHED, TRIP_NOT_DEPARTED, SHIPMENT_ALREADY_SETTLED")
    @RequiresPermission(resource = FulfillmentResources.DRIVER_TRIPS, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "dispatch-load", resourceId = "#loadId",
            details = "{milestone: 'ARRIVED', shipmentId: #shipmentId}")
    public ApiResponse<DriverTrips.DriverTripDetail> arrived(@PathVariable UUID loadId, @PathVariable UUID shipmentId,
            @Valid @RequestBody DriverTripMilestoneRequest request, @AuthenticatedUser CurrentUser driver) {
        return ApiResponse.ok(trips.arrived(loadId, shipmentId, request.version(), driver));
    }

    @PostMapping("/{loadId}/returned")
    @Operation(summary = "'Về kho' (09 BR-55): the RETURNED milestone and the trip COMPLETED, now - after DEPARTED, once "
            + "no shipment on the trip is HANDED_OVER; the vehicle and the driver are free again. 404 LOAD_NOT_FOUND; "
            + "409 TRACKING_MILESTONE_ALREADY_RECORDED, OPTIMISTIC_LOCK, TRACKING_MILESTONE_LOAD_NOT_DISPATCHED, "
            + "TRIP_NOT_DEPARTED, TRIP_SHIPMENTS_PENDING (details.shipmentCodes)")
    @RequiresPermission(resource = FulfillmentResources.DRIVER_TRIPS, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "dispatch-load", resourceId = "#loadId",
            details = "{milestone: 'RETURNED'}")
    public ApiResponse<DriverTrips.DriverTripDetail> returned(@PathVariable UUID loadId,
            @Valid @RequestBody DriverTripMilestoneRequest request, @AuthenticatedUser CurrentUser driver) {
        return ApiResponse.ok(trips.returned(loadId, request.version(), driver));
    }
}
