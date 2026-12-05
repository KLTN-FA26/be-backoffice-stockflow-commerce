package com.stockflow.fulfillment.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.label.LabelFonts;
import com.stockflow.common.label.CartonLabelListSheet;
import com.stockflow.common.label.ShippingLabelSheet;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.fulfillment.internal.controller.dto.CartonCheckQueueRowResponse;
import com.stockflow.fulfillment.internal.controller.dto.CartonCheckSessionResponse;
import com.stockflow.fulfillment.internal.controller.dto.CartonLabelScanRequest;
import com.stockflow.fulfillment.internal.controller.dto.CartonRemovalRequest;
import com.stockflow.fulfillment.internal.controller.dto.CartonScanRequest;
import com.stockflow.fulfillment.internal.controller.dto.CartonSelectionRequest;
import com.stockflow.fulfillment.internal.controller.dto.PackingAssignmentRequest;
import com.stockflow.fulfillment.internal.controller.dto.ScanPreviewResponse;
import com.stockflow.fulfillment.internal.domain.CartonCheck;
import com.stockflow.fulfillment.internal.service.CartonChecks;
import com.stockflow.fulfillment.internal.service.ScanPreviews;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * The carton check and labelling station (team plan 4C-6; kltn-docs 08), at the dispatch area: the queue, the check
 * session of a task, the labels (issue, print, print the whole set, reprint), "Thử quét" and removing a damaged carton.
 * Nobody scans a carton to check it (owner decisions XUAT3-KT, XUAT2-KT-BO, 04/12/2026): the session's labels print as ONE
 * set ({@code print-set}), and "Đã kiểm thùng" - {@code POST /tasks/{taskId}/packing-completion} on
 * {@code FulfillmentController}, which makes the labelled cartons one shipment - is refused until that set was printed
 * and every carton's current label with it. "Thử quét" ({@code scan-preview}) says what a code is and writes nothing. The
 * two scans of the old check (LC-KHOP-0212) are still here, for the mobile app of before, until they go.
 *
 * <p>{@code fulfillment-packages:READ} to look at the queue and a session and to try a scan; {@code fulfillment-packing}
 * to work the station: UPDATE to start, scan, label, print the set, reprint and remove, READ to print labels, and
 * APPROVE to work another worker's session (the warehouse manager, checked in the service - 08 BR-06). Printing the set
 * asks no owner. Every call is limited to the caller's warehouses. No new permission: these are the packing station's,
 * which the check station replaces.</p>
 */
@RestController
@RequestMapping("/api/v1/fulfillment")
@Validated
class CartonCheckController {

    private final CartonChecks checks;
    private final CartonCheckWebMapper mapper;
    private final LabelFonts fonts;
    private final ScanPreviews scanPreviews;

    CartonCheckController(CartonChecks checks, CartonCheckWebMapper mapper, LabelFonts fonts,
                          ScanPreviews scanPreviews) {
        this.checks = checks;
        this.mapper = mapper;
        this.fonts = fonts;
        this.scanPreviews = scanPreviews;
    }

    /**
     * The orders at the check station, the task touched last first (08 §4.1 step 1; SORT-FIFO-0303, SORT-COL-0303).
     * {@code status}: none or {@code QUEUED} the checks still to do (pending, in progress), {@code ALL} every check -
     * finished ones too - or one of {@code PENDING}, {@code IN_PROGRESS}, {@code COMPLETED}, {@code CANCELLED}.
     * {@code search}: a part of the task number, the order number, or the LPN or label code of one of the check's
     * cartons, in any case; with the status and the warehouse, not instead of them.
     */
    @GetMapping("/packing-queue")
    @RequiresPermission(resource = FulfillmentResources.PACKAGES, action = Action.READ)
    public ApiResponse<PageResponse<CartonCheckQueueRowResponse>> queue(@AuthenticatedUser CurrentUser actor,
            @RequestParam(required = false) UUID warehouseId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size) {
        return ApiResponse.ok(checks.queue(warehouseId, status, search, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size, actor).map(mapper::toResponse));
    }

    /**
     * A worker starts the order's check (08 §4.1 step 2); again, answered as it is. 409 PACKING_NOT_READY before every
     * carton is at the dispatch area (a task still STAGED included), PACKING_TAKEN for another worker. The same
     * transaction issues the shipping labels (version 1) of every carton that has none (owner decision
     * LC-MOBPHAT-0212): web or mobile, the client calls nothing more, and the mobile app never prints. It never fails
     * for want of a label: an order on hold leaves the cartons unlabelled and the session
     * says why ({@code holdReason}, {@code labelsToPrint}).
     */
    @PostMapping("/tasks/{taskId}/packing-start")
    @RequiresPermission(resource = FulfillmentResources.PACKING, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "fulfillment-task", resourceId = "#taskId")
    public ApiResponse<CartonCheckSessionResponse> start(@PathVariable UUID taskId,
                                                         @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(checks.start(taskId, actor)));
    }

    /**
     * A warehouse manager hands the session that is in progress to another warehouse staff member (08 BR-12); the
     * answer is the session, now held by them. 400 VALIDATION_FAILED on {@code assignedUserId} for someone who cannot
     * take it; 409 PACK_STATE_CONFLICT unless the session is in progress or when they hold it already.
     */
    @PutMapping("/tasks/{taskId}/packing-assignment")
    @RequiresPermission(resource = FulfillmentResources.PACKING_ASSIGNMENT, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "fulfillment-task", resourceId = "#taskId",
            details = "{change: 'packing-session-reassigned', assignedUserId: #request.assignedUserId()}")
    public ApiResponse<CartonCheckSessionResponse> reassign(@PathVariable UUID taskId,
            @Valid @RequestBody PackingAssignmentRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(checks.reassign(taskId, request.assignedUserId(), actor)));
    }

    @GetMapping("/tasks/{taskId}/packing-session")
    @RequiresPermission(resource = FulfillmentResources.PACKAGES, action = Action.READ)
    public ApiResponse<CartonCheckSessionResponse> session(@PathVariable UUID taskId,
                                                           @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(checks.session(taskId, actor)));
    }

    /**
     * One LPN scanned (08 §4.2 step 3; no longer how a check is done, see the class): the carton is CHECKED; again, 200
     * with nothing changed. 409 CARTON_NOT_IN_TASK
     * for a carton not picked for this task.
     */
    @PostMapping("/tasks/{taskId}/carton-checks")
    @RequiresPermission(resource = FulfillmentResources.PACKING, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "fulfillment-task", resourceId = "#taskId")
    public ApiResponse<CartonCheckSessionResponse> check(@PathVariable UUID taskId,
            @Valid @RequestBody CartonScanRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(checks.check(taskId, request.lpn(), actor)));
    }

    /**
     * Issues the shipping labels (08 §4.3; owner decisions LC-IN-0212, LC-MOBPHAT-0212) for the cartons named, or with no
     * body for every carton that has none. {@code packing-start} issues them already, so after it this is a retry that
     * changes nothing; it is still how a carton received since gets its label, and how the labels are issued once a
     * hold that stopped them at the start is resolved. Each takes its carton spec's size
     * and weight and gets label version 1; a carton's status does not change, and nothing is locked. 422 CARTON_SPEC_UNMEASURED
     * naming the SKUs whose carton spec has no size or weight (BR-07); 409 PACK_ORDER_ON_HOLD while the order is held. A
     * retry is 200 with nothing changed. Then print them: {@code POST .../shipping-labels}.
     */
    @PostMapping("/tasks/{taskId}/carton-labels")
    @RequiresPermission(resource = FulfillmentResources.PACKING, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "fulfillment-task", resourceId = "#taskId")
    public ApiResponse<CartonCheckSessionResponse> label(@PathVariable UUID taskId,
            @Valid @RequestBody(required = false) CartonSelectionRequest request,
            @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(checks.label(taskId, request == null ? null : request.lpns(), actor)));
    }

    /**
     * The second scan of a carton's check (owner decisions LC-KHOP-0212, LC-Q1; no longer how a check is done, see the
     * class: kept for the mobile app of before): after its LPN ({@code carton-checks}), the code on its shipping label. It must be the label of that very carton, at its latest version; then the carton
     * is LABELED, "checked", with nothing to confirm. A code with no {@code -V<n>} is read as the latest version. 409
     * LABEL_SCANNED_AS_LPN is for {@code carton-checks}; here: LPN_SCANNED_AS_LABEL, LABEL_NOT_IN_SESSION, LABEL_VOIDED
     * (details.currentVersion), LABEL_NOT_FOR_CARTON (details.lpn), LABEL_CARTON_REMOVED, LABEL_NOT_PRINTED,
     * LABEL_REPRINT_NEEDED. The same label again is 200 with nothing changed.
     */
    @PostMapping("/tasks/{taskId}/carton-label-scans")
    @RequiresPermission(resource = FulfillmentResources.PACKING, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "fulfillment-task", resourceId = "#taskId")
    public ApiResponse<CartonCheckSessionResponse> scanLabel(@PathVariable UUID taskId,
            @Valid @RequestBody CartonLabelScanRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(checks.scanLabel(taskId, request.lpn(), request.labelCode(), actor)));
    }

    /**
     * A torn or lost label printed again (08 BR-08), for any carton that has a label: its version goes up, the old label is
     * void and the carton needs the new one printed ({@code shipping-labels}) before "Đã kiểm thùng" - no scan again
     * (XUAT3-KT); {@code reason} (TORN, LOST, UNREADABLE, SPEC_CHANGED,
     * OTHER) is optional and kept in the print history. Its size and weight follow the carton spec as it is now unless a load plan or a vehicle holds the carton. Only the worker who started
     * the session or a warehouse manager (BR-06), also once it is completed. Send {@code fromVersion}, the version on
     * the label being replaced: a retry once the carton is past it answers 200 with nothing changed (an
     * {@code Idempotency-Key} does the same). Without it every call is a new version.
     */
    @PostMapping("/tasks/{taskId}/cartons/{lpn}/label-reprint")
    @RequiresPermission(resource = FulfillmentResources.PACKING, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "fulfillment-task", resourceId = "#taskId")
    public ApiResponse<CartonCheckSessionResponse> reprint(@PathVariable UUID taskId,
            @PathVariable @Size(max = 30) String lpn, @RequestParam(required = false) @Min(1) Integer fromVersion,
            @RequestParam(required = false) String reason, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(checks.reprint(taskId, lpn, fromVersion, reasonOf(reason), actor)));
    }

    /**
     * A carton damaged outside removed from the order (08 §4.2 step 4): REMOVED, in the put-back queue to go into a
     * quarantine area. Again, 200 with nothing changed; 409 PACKAGE_SHIPPED once it is in a shipment.
     */
    @PostMapping("/tasks/{taskId}/cartons/{lpn}/removal")
    @RequiresPermission(resource = FulfillmentResources.PACKING, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "fulfillment-task", resourceId = "#taskId")
    public ApiResponse<CartonCheckSessionResponse> remove(@PathVariable UUID taskId,
            @PathVariable @Size(max = 30) String lpn,
            @Valid @RequestBody(required = false) CartonRemovalRequest request,
            @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(checks.remove(taskId, lpn, request == null ? null : request.note(),
                actor)));
    }

    /**
     * The shipping labels as a PDF, one 100 x 150 mm page per carton (08 §4.3 step 6): the cartons named, or every
     * carton that has a label and is in no shipment yet. The label's barcode and QR carry the label code with its version
     * (the LPN is a small line of text). Prints the current version and records the print (XUAT3-KT): each carton printed
     * has that version of its label printed, by the caller, now - how a carton received after the set, or one whose label
     * was printed again, stops "needing its label printed". Send {@code Accept: application/pdf, application/json}:
     * errors come as the JSON envelope - 409 LABEL_NOT_PRINTED for a carton with no label. The permission stays
     * {@code fulfillment-packing:READ}.
     */
    @PostMapping(value = "/tasks/{taskId}/shipping-labels", produces = MediaType.APPLICATION_PDF_VALUE)
    @RequiresPermission(resource = FulfillmentResources.PACKING, action = Action.READ)
    public ResponseEntity<byte[]> shippingLabels(@PathVariable UUID taskId,
            @Valid @RequestBody(required = false) CartonSelectionRequest request,
            @AuthenticatedUser CurrentUser actor) {
        List<ShippingLabelSheet.ShippingLabel> labels = checks.labels(taskId,
                request == null ? null : request.lpns(), actor);
        byte[] pdf = ShippingLabelSheet.render(fonts, labels);
        String fileName = "shipping-labels-%s.pdf".formatted(labels.getFirst().orderNumber());
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(fileName).build()
                        .toString())
                .body(pdf);
    }

    /**
     * "In bộ mẫu in" (XUAT3-KT): the session's whole set as ONE PDF - every 100 x 150 mm label of the cartons not removed
     * and not handed over (in no shipment, or in one waiting at dispatch), then the A4 "In toàn bộ" sheet - and the print
     * is recorded: the set (who, when, how many labels) and, on each of those cartons, the version of its label printed.
     * The first print makes the set ("Tạo mẫu in"); printed again it is the same set, as often as wanted and after "Đã
     * kiểm thùng" too, until the cartons are handed over - no label version goes up, nothing is voided, each print is
     * one more row of {@code printSetHistory} (owner decision 05/12/2026). Printed while out of date
     * ({@code printSetStale}) it is made again ("Tạo lại mẫu in"). Issues the labels of the cartons that have
     * none first, with the rules and refusals of {@code carton-labels}: 409 PACK_ORDER_ON_HOLD, 422 CARTON_SPEC_UNMEASURED
     * (naming the SKUs). Anyone who works at the station may print it (no owner check; {@code fulfillment-packing:UPDATE});
     * printed again it is another print, with the cartons received since. 409 PACK_STATE_CONFLICT while the session is
     * not started or was cancelled; 409 LABEL_NOT_PRINTED when no carton qualifies (every one handed over). The answer is the file
     * {@code bo-mau-in-<order number>.pdf}, not stored; read {@code printSet} of the session for the record. Send
     * {@code Accept: application/pdf, application/json}: errors come as the JSON envelope.
     */
    @PostMapping(value = "/tasks/{taskId}/print-set", produces = MediaType.APPLICATION_PDF_VALUE)
    @RequiresPermission(resource = FulfillmentResources.PACKING, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "fulfillment-task", resourceId = "#taskId")
    public ResponseEntity<byte[]> printSet(@PathVariable UUID taskId, @AuthenticatedUser CurrentUser actor) {
        CartonChecks.PrintedSet printed = checks.printSet(taskId, actor);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename("bo-mau-in-%s.pdf".formatted(printed.orderNumber())).build().toString())
                .body(printed.pdf());
    }

    /**
     * "Thử quét" (XUAT3-KT): what the code is - a carton's LPN, the code of a shipping label (its version, and whether it
     * is the latest), or nothing known - as seen from this session, and whether it is of this session. <b>Writes
     * nothing</b>: no lock, no audit, no state. A carton of a warehouse the caller is not assigned to, and a label
     * version never issued, are {@code UNKNOWN}. 400 VALIDATION_FAILED for a blank code or one over 64 characters.
     */
    @GetMapping("/tasks/{taskId}/scan-preview")
    @RequiresPermission(resource = FulfillmentResources.PACKAGES, action = Action.READ)
    public ApiResponse<ScanPreviewResponse> scanPreview(@PathVariable UUID taskId,
            @RequestParam @NotBlank @Size(max = ScanPreviews.MAX_CODE_LENGTH) String code) {
        return ApiResponse.ok(mapper.toResponse(scanPreviews.forTask(taskId, code)));
    }

    /**
     * The print-all sheet of the session as an A4 PDF (owner decision LC-SHEET-0212), set like the pick sheet: one row
     * per carton that has a label, is not removed and is in no shipment yet - its LPN on the left, the code of its
     * label on the right, each as a QR code and a Code 128 barcode. Besides the 100 x 150 mm labels, not instead of them.
     * 409 LABEL_NOT_PRINTED when no carton has a label.
     */
    @GetMapping(value = "/tasks/{taskId}/packing-sheet", produces = MediaType.APPLICATION_PDF_VALUE)
    @RequiresPermission(resource = FulfillmentResources.PACKAGES, action = Action.READ)
    public ResponseEntity<byte[]> labelSheet(@PathVariable UUID taskId, @AuthenticatedUser CurrentUser actor) {
        CartonChecks.LabelSheetView view = checks.labelSheet(taskId, actor);
        byte[] pdf = CartonLabelListSheet.render(fonts, view.orderNumber(), view.taskNumber(), view.warehouse(),
                view.rows().stream().map(r -> new CartonLabelListSheet.Row(r.lpn(), r.labelBarcode(), r.sku(),
                        r.quantity())).toList());
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename("packing-sheet-%s.pdf".formatted(view.orderNumber())).build().toString())
                .body(pdf);
    }

    private static CartonCheck.ReprintReason reasonOf(String reason) {
        if (reason == null || reason.isBlank()) {
            return null;
        }
        try {
            return CartonCheck.ReprintReason.valueOf(reason.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            throw new com.stockflow.common.error.BusinessException(
                    com.stockflow.common.error.ErrorCode.UNSUPPORTED_PARAMETER, "Unknown reprint reason",
                    List.of(com.stockflow.common.api.FieldError.of("reason", "must be one of "
                            + java.util.Arrays.toString(CartonCheck.ReprintReason.values()))));
        }
    }
}
