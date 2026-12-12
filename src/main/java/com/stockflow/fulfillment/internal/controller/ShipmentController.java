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
import com.stockflow.fulfillment.internal.controller.dto.OutcomeCorrectionRequest;
import com.stockflow.fulfillment.internal.controller.dto.FailureReasonCorrectionRequest;
import com.stockflow.fulfillment.internal.controller.dto.DeliveryRecordRequest;
import com.stockflow.fulfillment.internal.controller.dto.OnBehalfDeliveryRequest;
import com.stockflow.fulfillment.internal.controller.dto.WaybillFileResponse;
import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.service.DeliveryRecords;
import com.stockflow.fulfillment.internal.controller.dto.ShipmentCancellationRequest;
import com.stockflow.fulfillment.internal.controller.dto.ShipmentResponse;
import com.stockflow.fulfillment.internal.controller.dto.ShipmentRowResponse;
import com.stockflow.fulfillment.internal.service.DeliveryNoteService;
import com.stockflow.fulfillment.internal.service.DeliveryOutcomeEvidence;
import com.stockflow.fulfillment.internal.service.OutcomeCorrections;
import com.stockflow.fulfillment.internal.service.ShipmentCancellations;
import com.stockflow.fulfillment.internal.service.Shipments;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
 * Shipments in the back office (G4-2a; kltn-docs 09 §5): the list load plans are built from, a shipment's parcels and
 * timeline, its delivery note to print and sign (§4.2; the signed copy is its POD), and the outcome recorded when the
 * carrier reports back (§4.3).
 *
 * <p>Outcomes have a resource of their own, {@code fulfillment-delivery-outcomes}: UPDATE records one, and on its own
 * only RETURNED (09 §5 "Warehouse": the warehouse manager may record a shipment back at the warehouse until the
 * returns receipt, SCRUM-295, records it itself); DELIVERED and DELIVERY_FAILED also need APPROVE (09 BR-02), the
 * warehouse manager's since the order coordinator role was retired (17 BR-27, team plan 5-7), as they move the order
 * and bill it.</p>
 *
 * <p>A shipment waiting for dispatch is cancelled by the warehouse manager ({@code fulfillment-shipment-cancellations},
 * 09 §5.1; RTM-RTDCANCEL): the order is held for stock and the cartons are replaced (see
 * {@link ShipmentCancellations}).</p>
 */
@RestController
@RequestMapping("/api/v1/fulfillment/shipments")
@Tag(name = "Fulfillment - dispatch")
class ShipmentController {

    private final Shipments shipments;
    private final DispatchWebMapper mapper;
    private final DeliveryNoteService deliveryNotes;
    private final ShipmentCancellations cancellations;
    private final DeliveryOutcomeEvidence evidence;
    private final DeliveryRecords deliveries;
    private final OutcomeCorrections corrections;

    ShipmentController(Shipments shipments, DispatchWebMapper mapper, DeliveryNoteService deliveryNotes,
                       ShipmentCancellations cancellations, DeliveryOutcomeEvidence evidence,
                       DeliveryRecords deliveries, OutcomeCorrections corrections) {
        this.corrections = corrections;
        this.evidence = evidence;
        this.deliveries = deliveries;
        this.shipments = shipments;
        this.mapper = mapper;
        this.deliveryNotes = deliveryNotes;
        this.cancellations = cancellations;
    }

    @GetMapping
    @Operation(summary = "Shipments of the caller's warehouses, changed last first; filters warehouseId, status "
            + "(READY_TO_DISPATCH, HANDED_OVER, DELIVERED, DELIVERY_FAILED, RETURNED, CANCELLED), orderId, "
            + "search (code)")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    public ApiResponse<PageResponse<ShipmentRowResponse>> list(@RequestParam(required = false) UUID warehouseId,
            @RequestParam(required = false) String status, @RequestParam(required = false) UUID orderId,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "0") int page, @RequestParam(required = false) Integer size) {
        return ApiResponse.ok(shipments.list(warehouseId, status, orderId, search, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size).map(mapper::toResponse));
    }

    @GetMapping("/{shipmentId}")
    @Operation(summary = "A shipment with its parcels and timeline; 404 SHIPMENT_NOT_FOUND")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    public ApiResponse<ShipmentResponse> get(@PathVariable UUID shipmentId) {
        return ApiResponse.ok(mapper.toResponse(shipments.get(shipmentId)));
    }

    @GetMapping(value = "/{shipmentId}/delivery-note", produces = MediaType.APPLICATION_PDF_VALUE)
    @Operation(summary = "The shipment's delivery note as a PDF (09 §4.2): shipment code as barcode and QR, order, "
            + "contract and delivery batch, customer and delivery address, vehicle, cartons by SKU with their LPNs, "
            + "three signatures; once signed, its photo or scan is the shipment's POD. Printable from "
            + "READY_TO_DISPATCH on; 409 SHIPMENT_STATE_CONFLICT for a cancelled shipment, 404 SHIPMENT_NOT_FOUND, "
            + "403 for a shipment of another warehouse")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    public ResponseEntity<byte[]> deliveryNote(@PathVariable UUID shipmentId) {
        DeliveryNoteService.Pdf pdf = deliveryNotes.deliveryNote(shipmentId);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().filename(pdf.fileName()).build()
                        .toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(pdf.content());
    }

    @PostMapping("/{shipmentId}/delivery-outcome")
    @Operation(summary = "'Nhập thay' (09 §4.3, BR-50, GT-16): the warehouse manager enters the shipment's delivery on "
            + "the driver's behalf, with the driver's body and rules (DELIVERED / DELIVERED_WITH_EXCEPTIONS / FAILED, "
            + "proofs, cartons, photos, incidents - see POST /driver/trips/{id}/shipments/{shipmentId}/delivery), "
            + "onBehalfNote (required) and the shipment's version; the trip's DEPARTED and the shipment's ARRIVED are "
            + "entered on behalf with it when missing. The order follows (a delivery makes the batch's installments "
            + "after delivery due; one with exceptions does not, P6/P8). fulfillment-delivery-outcomes:UPDATE and "
            + ":APPROVE (403 without). {\"outcome\":\"RETURNED\"} alone still records a failed shipment back at the "
            + "warehouse (until the return receipt does it, P7). 400 VALIDATION_FAILED, DELIVERY_CARTONS_INCOMPLETE, "
            + "DELIVERY_EXCEPTION_SHAPE, DELIVERY_INCIDENT_REQUIRED, DELIVERY_FILES_INVALID, DELIVERY_REASON_RETIRED; "
            + "409 OPTIMISTIC_LOCK, SHIPMENT_ALREADY_SETTLED, SHIPMENT_NOT_ON_TRIP, TRACKING_MILESTONE_LOAD_NOT_DISPATCHED,"
            + " SHIPMENT_STATE_CONFLICT")
    @RequiresPermission(resource = FulfillmentResources.DELIVERY_OUTCOMES, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "shipment", resourceId = "#shipmentId",
            details = "{result: #request.result(), outcome: #request.outcome(), onBehalf: true}")
    public ApiResponse<ShipmentResponse> recordOutcome(@PathVariable UUID shipmentId,
            @Valid @RequestBody OnBehalfDeliveryRequest request, @AuthenticatedUser CurrentUser actor) {
        // 09 BR-02, WF-05 Q-7: every outcome takes APPROVE as well - required by the services, for every caller.
        if (request.returned()) {
            return ApiResponse.ok(mapper.toResponse(evidence.recordOutcome(shipmentId, new Shipments.Outcome(
                    "RETURNED", null, null, null), List.of(), actor)));
        }
        DeliveryRecordRequest delivery = request.delivery();
        if (delivery.result() == null || delivery.result().isBlank() || delivery.version() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A delivery entered on behalf has its result and "
                    + "the shipment's version", List.of(FieldError.of("result", "required"),
                    FieldError.of("version", "required")));
        }
        actor.require(FulfillmentResources.DELIVERY_OUTCOMES, Action.APPROVE);
        deliveries.record(deliveries.tripIdOf(shipmentId), shipmentId, new DeliveryRecords.Recording(
                delivery.toRequest(), delivery.version(), delivery.onBehalfNote()),
                DeliveryRecords.Recorder.ON_BEHALF, actor);
        return ApiResponse.ok(mapper.toResponse(shipments.get(shipmentId)));
    }

    @GetMapping("/{shipmentId}/cartons")
    @Operation(summary = "The cartons of the shipment on its trip's vehicle (every shipping carton of one on no trip): "
            + "packageId, labelCode, lpn, sku, productName - to enter a delivery by carton. 404 SHIPMENT_NOT_FOUND")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    public ApiResponse<List<DeliveryRecords.CartonLine>> cartons(@PathVariable UUID shipmentId) {
        return ApiResponse.ok(deliveries.shipmentCartons(shipmentId));
    }

    @GetMapping("/{shipmentId}/files/{fileId}/download-url")
    @Operation(summary = "A short-lived link saving a file of the shipment's delivery record (a proof of delivery, a "
            + "failure photo, a refused carton's photo, a photo of an incident of the shipment) under its name; "
            + "audited. 404 NOT_FOUND")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    @Auditable(action = AuditAction.EXPORT, resourceType = "delivery-file", resourceId = "#fileId",
            details = "{shipmentId: #shipmentId}")
    public ResponseEntity<ApiResponse<WaybillFileResponse.Link>> fileLink(@PathVariable UUID shipmentId,
                                                                         @PathVariable UUID fileId) {
        var link = deliveries.shipmentFileLink(shipmentId, fileId);
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(ApiResponse.ok(new WaybillFileResponse.Link(link.url(), link.expiresAt())));
    }

    @PostMapping("/{shipmentId}/cancellation")
    @Operation(summary = "Cancel a shipment waiting for dispatch (09 §5.1, RTM-RTDCANCEL), with a reason and the "
            + "cartons found damaged: the shipment CANCELLED, its cartons out of it, their labels void; the damaged "
            + "ones wait in the put-back queue for quarantine, the others for a bin; the order ON_HOLD (INVENTORY) until "
            + "the warehouse manager reallocates replacements (POST /tasks/{taskId}/pick-lines/{lineId}/reallocation), "
            + "which are picked and checked into a new shipment - the check reopened even when it was COMPLETED. "
            + "fulfillment-shipment-cancellations:UPDATE. 400 VALIDATION_FAILED (no reason; a damaged carton not in the "
            + "shipment); 409 SHIPMENT_STATE_CONFLICT unless READY_TO_DISPATCH; 409 PACKAGE_IN_LOAD_PLAN while in a "
            + "live load plan or on an open load; 409 PACKAGE_UNLOAD_PENDING while a carton is to be scanned off a "
            + "vehicle called off")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENT_CANCELLATIONS, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "shipment", resourceId = "#shipmentId")
    public ApiResponse<ShipmentResponse> cancel(@PathVariable UUID shipmentId,
            @Valid @RequestBody ShipmentCancellationRequest request, @AuthenticatedUser CurrentUser actor) {
        cancellations.cancel(shipmentId, new ShipmentCancellations.Cancellation(request.reason(),
                request.damagedPackageIds()), actor);
        return ApiResponse.ok(mapper.toResponse(shipments.get(shipmentId)));
    }

    @PostMapping("/{shipmentId}/delivery-outcome-correction")
    @Operation(summary = "The warehouse manager corrects a delivery result (09 §4.3 step 10, §5.1; E17; P6): outcome "
            + "DELIVERED | DELIVERED_WITH_EXCEPTIONS | DELIVERY_FAILED - every direction, and DELIVERED_WITH_EXCEPTIONS "
            + "to itself with other cartons - with the shipment's version, a reason and 1-5 evidenceUploadIds (uploads "
            + "of kind POD when the new result has cartons received, FAILURE_EVIDENCE when it failed, through POST "
            + ".../delivery-outcome/uploads); cartons (every carton on the vehicle) with DELIVERED_WITH_EXCEPTIONS and "
            + "with DELIVERY_FAILED / REFUSED, a carton refused before for the same criterion keeping its photos; "
            + "incidents covering missing or damaged cartons not in a standing one. The driver's record is not "
            + "changed; the corrections are listed on the shipment. 409 DELIVERY_CORRECTION_ORDER_COMPLETED, "
            + "DELIVERY_CORRECTION_NOT_ALLOWED (no result yet, RETURNED), DELIVERY_CORRECTION_RETURNED_CARTON "
            + "(details.packageIds), OPTIMISTIC_LOCK, ORDER_DELIVERY_HAS_RETURN; 400 DELIVERY_CORRECTION_NOTHING_CHANGED, "
            + "DELIVERY_CARTONS_INCOMPLETE, DELIVERY_EXCEPTION_SHAPE, DELIVERY_INCIDENT_REQUIRED, DELIVERY_FILES_INVALID, "
            + "DELIVERY_REASON_RETIRED, VALIDATION_FAILED")
    @RequiresPermission(resource = FulfillmentResources.DELIVERY_CORRECTIONS, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "shipment", resourceId = "#shipmentId",
            details = "{outcome: #request.outcome()}")
    public ApiResponse<ShipmentResponse> correctOutcome(@PathVariable UUID shipmentId,
            @Valid @RequestBody OutcomeCorrectionRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(corrections.correct(shipmentId, request.toCorrection(), actor)));
    }

    @PostMapping("/{shipmentId}/failure-reason-correction")
    @Operation(summary = "Correct the failure reason of a failed or returned shipment once the real one is known, with "
            + "why (09 edge: a return the carrier reported first is recorded OTHER); the status does not change. "
            + "409 SHIPMENT_STATE_CONFLICT for a shipment neither failed nor returned; 409 "
            + "SHIPMENT_FAILURE_REASON_LOCKED once its returned goods were received and their case opened")
    @RequiresPermission(resource = FulfillmentResources.DELIVERY_CORRECTIONS, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "shipment", resourceId = "#shipmentId")
    public ApiResponse<ShipmentResponse> correctFailureReason(@PathVariable UUID shipmentId,
            @Valid @RequestBody FailureReasonCorrectionRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(shipments.correctFailureReason(shipmentId,
                new Shipments.ReasonCorrectionRequest(request.failureReason(), request.note(), request.reason()),
                actor)));
    }
}
