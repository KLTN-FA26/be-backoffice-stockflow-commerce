package com.stockflow.fulfillment.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.fulfillment.internal.controller.dto.IncidentCancellationRequest;
import com.stockflow.fulfillment.internal.controller.dto.IncidentPackagesRequest;
import com.stockflow.fulfillment.internal.controller.dto.IncidentRequest;
import com.stockflow.fulfillment.internal.controller.dto.LoadResponse;
import com.stockflow.fulfillment.internal.controller.dto.WaybillFileResponse;
import com.stockflow.fulfillment.internal.service.DeliveryRecords;
import com.stockflow.fulfillment.internal.service.Dispatching;
import com.stockflow.fulfillment.internal.service.IncidentCorrections;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Transport incidents on the load's page (kltn-docs 09 §4.3 step 9, BR-53; XR-5; delivery rounds P5, P6): the
 * warehouse manager records one for the driver (entered by the manager), on a trip that left - out or back - cancels
 * one or replaces its cartons (P6), and reads its photos. The trip's incidents are listed on the load ({@code LoadResponse.incidents}); the driver's own are
 * {@code POST /driver/trips/{id}/incidents} and recorded with a delivery.
 */
@RestController
@RequestMapping("/api/v1/fulfillment/loads")
@Tag(name = "Fulfillment - dispatch")
class TransportIncidentController {

    private final DeliveryRecords deliveries;
    private final Dispatching dispatching;
    private final DispatchWebMapper mapper;
    private final IncidentCorrections corrections;

    TransportIncidentController(DeliveryRecords deliveries, Dispatching dispatching, DispatchWebMapper mapper,
                                IncidentCorrections corrections) {
        this.corrections = corrections;
        this.deliveries = deliveries;
        this.dispatching = dispatching;
        this.mapper = mapper;
    }

    @PostMapping("/{loadId}/incidents")
    @Operation(summary = "A transport incident entered by the warehouse manager (09 BR-53): type LOST / DAMAGED / "
            + "OTHER, cause, the cartons (of the trip; of shipmentId when given), photos (uploads of kind INCIDENT "
            + "through POST /shipments/{id}/delivery-outcome/uploads), the trip's version; a trip that left (DISPATCHED "
            + "or COMPLETED). Answers the load with its incidents. 404 LOAD_NOT_FOUND; 409 OPTIMISTIC_LOCK, "
            + "TRACKING_MILESTONE_LOAD_NOT_DISPATCHED, SHIPMENT_NOT_ON_TRIP; 400 VALIDATION_FAILED, "
            + "DELIVERY_CARTONS_INCOMPLETE, DELIVERY_FILES_INVALID")
    @RequiresPermission(resource = FulfillmentResources.TRACKING_MILESTONES, action = Action.UPDATE)
    @Auditable(action = AuditAction.CREATE, resourceType = "transport-incident", resourceId = "#loadId",
            details = "{type: #request.type(), shipmentId: #request.shipmentId(), byManager: true}")
    public ApiResponse<LoadResponse> record(@PathVariable UUID loadId, @Valid @RequestBody IncidentRequest request,
                                            @AuthenticatedUser CurrentUser actor) {
        deliveries.recordIncident(loadId, request.toIncident(), request.shipmentId(), request.version(),
                DeliveryRecords.Recorder.ON_BEHALF, actor);
        return ApiResponse.ok(mapper.toResponse(dispatching.get(loadId)));
    }

    @PostMapping("/{loadId}/incidents/{incidentId}/cancellation")
    @Operation(summary = "The warehouse manager cancels a transport incident recorded by mistake, with a reason, once "
            + "(09 BR-53; P6). Answers the load with its incidents. 404 LOAD_NOT_FOUND, NOT_FOUND; 409 CONFLICT (cancelled "
            + "already); 400 VALIDATION_FAILED, DELIVERY_INCIDENT_REQUIRED (a missing or damaged carton in force on the "
            + "trip would be left in no standing incident; details.packageIds)")
    @RequiresPermission(resource = FulfillmentResources.DELIVERY_OUTCOMES, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "transport-incident", resourceId = "#incidentId",
            details = "{loadId: #loadId, cancelled: true}")
    public ApiResponse<LoadResponse> cancel(@PathVariable UUID loadId, @PathVariable UUID incidentId,
                                            @Valid @RequestBody IncidentCancellationRequest request,
                                            @AuthenticatedUser CurrentUser actor) {
        corrections.cancel(loadId, incidentId, request.reason(), actor);
        return ApiResponse.ok(mapper.toResponse(dispatching.get(loadId)));
    }

    @PutMapping("/{loadId}/incidents/{incidentId}/packages")
    @Operation(summary = "The warehouse manager replaces a standing transport incident's cartons (09 BR-53; P6): at "
            + "least one, cartons of the trip (of the incident's shipment when it names one). Answers the load with its "
            + "incidents. 404 LOAD_NOT_FOUND, NOT_FOUND; 409 CONFLICT (cancelled); 400 VALIDATION_FAILED, "
            + "DELIVERY_CARTONS_INCOMPLETE (details.unknownPackageIds), DELIVERY_INCIDENT_REQUIRED (details.packageIds)")
    @RequiresPermission(resource = FulfillmentResources.DELIVERY_OUTCOMES, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "transport-incident", resourceId = "#incidentId",
            details = "{loadId: #loadId, packageIds: #request.packageIds()}")
    public ApiResponse<LoadResponse> replacePackages(@PathVariable UUID loadId, @PathVariable UUID incidentId,
                                                     @Valid @RequestBody IncidentPackagesRequest request,
                                                     @AuthenticatedUser CurrentUser actor) {
        corrections.replacePackages(loadId, incidentId, request.packageIds(), actor);
        return ApiResponse.ok(mapper.toResponse(dispatching.get(loadId)));
    }

    @GetMapping("/{loadId}/files/{fileId}/download-url")
    @Operation(summary = "A short-lived link saving a photo of one of the trip's transport incidents under its name; "
            + "audited. 404 NOT_FOUND")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    @Auditable(action = AuditAction.EXPORT, resourceType = "transport-incident-file", resourceId = "#fileId",
            details = "{loadId: #loadId}")
    public ResponseEntity<ApiResponse<WaybillFileResponse.Link>> fileLink(@PathVariable UUID loadId,
                                                                         @PathVariable UUID fileId) {
        var link = deliveries.incidentFileLink(loadId, fileId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(new WaybillFileResponse.Link(link.url(), link.expiresAt())));
    }
}
