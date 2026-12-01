package com.stockflow.fulfillment.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.fulfillment.internal.service.PickSheetPdfRenderer;
import com.stockflow.fulfillment.internal.service.PickSheets;
import com.stockflow.identity.api.IdentityService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * The pick sheet of a task as a PDF: its cartons grouped by bin in walking order, every bin and carton as a QR code
 * and a Code 128 barcode, for a picker who walks with paper. Its own controller, as the LPN list has, since it answers
 * a binary on success and the JSON envelope on error. Same readers as the pick list
 * ({@code fulfillment-pick-lists:READ}, then the assignee or a manager of the task's warehouse).
 */
@RestController
@RequestMapping("/api/v1/fulfillment")
class PickSheetController {

    private final PickSheets sheets;
    private final PickSheetPdfRenderer renderer;
    private final IdentityService identities;

    PickSheetController(PickSheets sheets, PickSheetPdfRenderer renderer, IdentityService identities) {
        this.sheets = sheets;
        this.renderer = renderer;
        this.identities = identities;
    }

    /**
     * Two steps on purpose, as for the LPN list: the task is read in a read-only transaction that ends before the
     * renderer starts, so no database connection is held while the PDF is drawn.
     */
    @GetMapping(value = "/tasks/{taskId}/pick-sheet", produces = MediaType.APPLICATION_PDF_VALUE)
    @Operation(summary = "Print a task's pick sheet as a PDF",
            description = "An A4 paper under the StockFlowCommerce letterhead: the task's number, order, warehouse, "
                    + "destination and picker, then its cartons (lines OPEN, STAGED or PICKED) grouped by bin in "
                    + "walking order - one merged cell per bin with its QR code and Code 128 barcode, and per carton "
                    + "the LPN as a QR code, as text and as a Code 128 barcode, the SKU and name, the lot, the count "
                    + "and a box to tick; a total and three signatures at the end. Send Accept: application/pdf, "
                    + "application/json - errors are the usual JSON envelope: 403 for a task outside the caller's "
                    + "warehouses, 404 NOT_FOUND for an unknown task or one the caller may not read, 422 "
                    + "PICK_SHEET_EMPTY when the task has no carton to print.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "The sheet",
            content = @Content(mediaType = MediaType.APPLICATION_PDF_VALUE,
                    schema = @Schema(type = "string", format = "binary")))
    @RequiresPermission(resource = FulfillmentResources.PICK_LISTS, action = Action.READ)
    public ResponseEntity<byte[]> pickSheet(@PathVariable UUID taskId, @AuthenticatedUser CurrentUser actor) {
        PickSheets.Content content = sheets.read(taskId, actor);
        String printedBy = identities.displayNames(List.of(actor.userId()))
                .getOrDefault(actor.userId(), actor.username());
        byte[] pdf = renderer.render(content, printedBy);
        String number = content.task().taskNumber() == null ? taskId.toString() : content.task().taskNumber();
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename("pick-sheet-%s.pdf".formatted(number)).build()
                                .toString())
                .body(pdf);
    }
}
