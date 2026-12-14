package com.stockflow.fulfillment.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.storage.UploadSlot;
import com.stockflow.common.storage.UploadSlotRequest;
import com.stockflow.fulfillment.internal.controller.dto.DeliveryOutcomeCorrectionResponse;
import com.stockflow.fulfillment.internal.controller.dto.DeliveryUploadRequest;
import com.stockflow.fulfillment.internal.controller.dto.DeliveryUploadSlot;
import com.stockflow.fulfillment.internal.service.DeliveryRecords;
import com.stockflow.fulfillment.internal.controller.dto.WaybillFileResponse;
import com.stockflow.fulfillment.internal.service.DeliveryOutcomeEvidence;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * The evidence every delivery outcome a person sets comes with (decision 2026-12-04, kltn-docs 09 §4.3 steps 2 and 5):
 * the upload slots, one per file, taken before the outcome is recorded or corrected (who may record or correct may
 * upload for it), and the corrections of a shipment with their files, read with {@code fulfillment-shipments:READ}.
 * The outcome itself and its files are written together by {@code POST .../delivery-outcome} and
 * {@code POST .../delivery-outcome-correction} ({@link ShipmentController}).
 */
@RestController
@RequestMapping("/api/v1/fulfillment/shipments/{shipmentId}")
@Tag(name = "Fulfillment - dispatch")
class DeliveryOutcomeEvidenceController {

    private final DeliveryOutcomeEvidence evidence;

    DeliveryOutcomeEvidenceController(DeliveryOutcomeEvidence evidence) {
        this.evidence = evidence;
    }

    @PostMapping("/delivery-outcome/uploads")
    @Operation(summary = "A signed PUT for one file of a delivery the warehouse manager enters on the driver's behalf: "
            + "kind POD, FAILURE_EVIDENCE, REFUSAL or INCIDENT (as the driver's uploads; without kind the file is taken "
            + "for any), then fileName, contentType (PDF or image), sizeBytes, sha256; answers uploadId, method, "
            + "uploadUrl, headers, expiresAt. 409 SHIPMENT_STATE_CONFLICT unless the shipment is HANDED_OVER, "
            + "DELIVERY_FAILED, DELIVERED or DELIVERED_WITH_EXCEPTIONS")
    @RequiresPermission(resource = FulfillmentResources.DELIVERY_OUTCOMES, action = Action.UPDATE)
    public ResponseEntity<ApiResponse<DeliveryUploadSlot>> beginOutcomeUpload(@PathVariable UUID shipmentId,
            @Valid @RequestBody DeliveryUploadRequest request, @AuthenticatedUser CurrentUser actor) {
        DeliveryRecords.UploadKind kind = request.kind() == null || request.kind().isBlank() ? null
                : DeliveryRecords.UploadKind.of(request.kind());
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(DeliveryUploadSlot.of(evidence.beginUpload(shipmentId, request.slot(),
                        actor.userId(), kind == null ? null : "delivery:" + kind.name()))));
    }

    @PostMapping("/delivery-outcome-correction/uploads")
    @Operation(summary = "A signed PUT for one file proving a correction about to be made (PDF or image); its "
            + "uploadId goes into evidenceUploadIds of POST .../delivery-outcome-correction. 409 "
            + "SHIPMENT_STATE_CONFLICT unless the shipment is HANDED_OVER, DELIVERY_FAILED, DELIVERED or "
            + "DELIVERED_WITH_EXCEPTIONS")
    @RequiresPermission(resource = FulfillmentResources.DELIVERY_CORRECTIONS, action = Action.UPDATE)
    public ResponseEntity<ApiResponse<UploadSlot>> beginCorrectionUpload(@PathVariable UUID shipmentId,
                                                                         @Valid @RequestBody UploadSlotRequest request,
                                                                         @AuthenticatedUser CurrentUser actor) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(evidence.beginUpload(shipmentId, request, actor.userId())));
    }

    @GetMapping("/delivery-outcome-corrections")
    @Operation(summary = "The shipment's outcomes corrected by hand, oldest first, each with its evidence files")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    public ApiResponse<List<DeliveryOutcomeCorrectionResponse>> corrections(@PathVariable UUID shipmentId) {
        return ApiResponse.ok(evidence.corrections(shipmentId).stream().map(c -> new DeliveryOutcomeCorrectionResponse(
                c.id(), c.fromStatus(), c.toStatus(), c.failureReason(), c.failureNote(), c.reason(), c.correctedBy(),
                c.correctedByName(), c.correctedAt(), c.files().stream()
                        .map(f -> new DeliveryOutcomeCorrectionResponse.EvidenceFile(f.id(), f.fileName(),
                                f.contentType(), f.sizeBytes(), f.uploadedBy(), f.uploadedByName(), f.uploadedAt(),
                                f.proofOfDelivery()))
                        .toList(), c.cartonOutcomesChanged(), c.receivedBefore(), c.receivedAfter())).toList());
    }

    @GetMapping("/delivery-outcome-corrections/{correctionId}/files/{fileId}/download-url")
    @Operation(summary = "A short-lived link saving a file of a correction to a failure under its name; audited. A "
            + "correction to DELIVERED keeps its files as proofs of delivery: .../pod-files/{fileId}/download-url")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    public ResponseEntity<ApiResponse<WaybillFileResponse.Link>> downloadLink(@PathVariable UUID shipmentId,
                                                                             @PathVariable UUID correctionId,
                                                                             @PathVariable UUID fileId) {
        var link = evidence.downloadLink(shipmentId, correctionId, fileId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(new WaybillFileResponse.Link(link.url(), link.expiresAt())));
    }
}
