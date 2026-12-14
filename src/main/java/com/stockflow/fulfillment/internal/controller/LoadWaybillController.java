package com.stockflow.fulfillment.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.fulfillment.internal.controller.dto.WaybillFileResponse;
import com.stockflow.fulfillment.internal.service.LoadWaybillFiles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * A trip's waybill files of before, read-only (kltn-docs 09 §4.4, BR-28; XR-2, 10/12/2026: nothing is booked or
 * attached any more - the attaching calls went with it). Reading is {@code fulfillment-shipments:READ}, as the trip is.
 * Customers never see the files.
 */
@RestController
@RequestMapping("/api/v1/fulfillment/loads/{loadId}")
@Tag(name = "Fulfillment - dispatch")
class LoadWaybillController {

    private final LoadWaybillFiles files;

    LoadWaybillController(LoadWaybillFiles files) {
        this.files = files;
    }

    @GetMapping("/waybill-files")
    @Operation(summary = "The load's waybill files, oldest first")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    public ApiResponse<List<WaybillFileResponse>> list(@PathVariable UUID loadId) {
        return ApiResponse.ok(files.list(loadId).stream().map(LoadWaybillController::toResponse).toList());
    }

    @GetMapping("/waybill-files/{fileId}/download-url")
    @Operation(summary = "A short-lived link saving the waybill file under its name; audited")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    public ResponseEntity<ApiResponse<WaybillFileResponse.Link>> downloadLink(@PathVariable UUID loadId,
                                                                             @PathVariable UUID fileId) {
        var link = files.downloadLink(loadId, fileId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(new WaybillFileResponse.Link(link.url(), link.expiresAt())));
    }

    private static WaybillFileResponse toResponse(LoadWaybillFiles.WaybillFile f) {
        return new WaybillFileResponse(f.id(), f.loadId(), f.fileName(), f.contentType(), f.sizeBytes(),
                f.uploadedBy(), f.uploadedAt(), f.uploadedByName());
    }
}
