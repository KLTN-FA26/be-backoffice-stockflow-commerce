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
import com.stockflow.fulfillment.internal.controller.dto.BookingRequest;
import com.stockflow.fulfillment.internal.controller.dto.CancelLoadRequest;
import com.stockflow.fulfillment.internal.controller.dto.ControlledCancelRequest;
import com.stockflow.fulfillment.internal.controller.dto.ControlledCancelResponse;
import com.stockflow.fulfillment.internal.controller.dto.DriverRequest;
import com.stockflow.fulfillment.internal.controller.dto.HandoverRequest;
import com.stockflow.fulfillment.internal.controller.dto.LoadResponse;
import com.stockflow.fulfillment.internal.controller.dto.LoadRowResponse;
import com.stockflow.fulfillment.internal.controller.dto.LoadScanPreviewResponse;
import com.stockflow.fulfillment.internal.controller.dto.LoadScanRequest;
import com.stockflow.fulfillment.internal.controller.dto.ManifestResponse;
import com.stockflow.fulfillment.internal.controller.dto.ShipmentRemovalRequest;
import com.stockflow.fulfillment.internal.controller.dto.TrackingMilestoneRequest;
import com.stockflow.fulfillment.internal.controller.dto.UnloadOverrideRequest;
import com.stockflow.fulfillment.internal.controller.dto.UnloadRequest;
import com.stockflow.fulfillment.internal.service.Dispatching;
import com.stockflow.fulfillment.internal.service.DocumentPackService;
import com.stockflow.fulfillment.internal.service.IssueVoucherService;
import com.stockflow.fulfillment.internal.service.LoadScanPreviews;
import com.stockflow.fulfillment.internal.service.ManifestFiles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Booking and handover of a load plan's vehicles (SCRUM-288/292/293, SCRUM-392; kltn-docs 09 §4.2): every order ships
 * as a full truckload (09 BR-08), so a load is born from a confirmed plan, never opened by hand. Since 04/12/2026 a
 * vehicle is handed over by documents, not by scanning: the warehouse prints its document pack ({@code
 * POST .../document-pack}), ticks every document and confirms ({@code POST .../handover}); "Thử quét" ({@code GET
 * .../scan-preview}) only says what a code is; "Gỡ lô khỏi xe" ({@code POST .../shipment-removals}) takes shipments off a
 * booked vehicle. {@code fulfillment-shipments:READ} to look, print the vouchers and the manifest (managers too);
 * {@code fulfillment-dispatch:UPDATE} to book, print the pack, hand over and take shipments off - seeded for the
 * warehouse (09 §2 Dispatch Staff). The scanning, "loading started" and controlled-cancel calls below are for the loads
 * that were scanned before the change and leave with it. Calling a plan's vehicle off after loading
 * started, dropping one from its plan and confirming a parcel off without a scan is
 * {@code fulfillment-controlled-cancellations:UPDATE} (SCRUM-474). Every call is limited to the caller's warehouses.
 */
@RestController
@RequestMapping("/api/v1/fulfillment/loads")
@Tag(name = "Fulfillment - dispatch")
class DispatchController {

    private final Dispatching dispatching;
    private final DispatchWebMapper mapper;
    private final DocumentPackService documentPacks;
    private final IssueVoucherService vouchers;
    private final ManifestFiles manifestFiles;
    private final LoadScanPreviews scanPreviews;

    DispatchController(Dispatching dispatching, DispatchWebMapper mapper, DocumentPackService documentPacks,
                       IssueVoucherService vouchers, ManifestFiles manifestFiles, LoadScanPreviews scanPreviews) {
        this.dispatching = dispatching;
        this.mapper = mapper;
        this.documentPacks = documentPacks;
        this.vouchers = vouchers;
        this.manifestFiles = manifestFiles;
        this.scanPreviews = scanPreviews;
    }

    @GetMapping
    @Operation(summary = "Loads of the caller's warehouses, changed last first; status PLANNED, VEHICLE_BOOKED, LOADING, "
            + "DISPATCHED, CANCELLED (400 UNSUPPORTED_PARAMETER otherwise); search (case-insensitive, partial) in load "
            + "code, plate, waybill number (one in the system's own layout with a wrong check digit is 400 "
            + "WAYBILL_CHECK_DIGIT_INVALID), the load plan's code, the number of an order on the load or the code of a "
            + "shipment on it; each row lists its orders: orders[{orderId, orderNumber}], each order once, by order "
            + "number, from the shipments on the load now (taken off or cancelled ones left out)")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    public ApiResponse<PageResponse<LoadRowResponse>> list(@RequestParam(required = false) UUID warehouseId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String search, @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size) {
        return ApiResponse.ok(dispatching.list(warehouseId, status, search, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size).map(mapper::toResponse));
    }

    @GetMapping("/{loadId}")
    @Operation(summary = "A load with its manifest: shipments, parcels, which are on the vehicle, and its orders "
            + "(orders[{orderId, orderNumber}], as in the list); 404 LOAD_NOT_FOUND")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    public ApiResponse<LoadResponse> get(@PathVariable UUID loadId) {
        return ApiResponse.ok(mapper.toResponse(dispatching.get(loadId)));
    }

    @GetMapping("/{loadId}/manifest")
    @Operation(summary = "The manifest to print (09 §4.2 step 5): shipments, recipients, parcels")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    public ApiResponse<ManifestResponse> manifest(@PathVariable UUID loadId) {
        return ApiResponse.ok(mapper.toResponse(dispatching.manifest(loadId)));
    }

    @GetMapping(value = "/{loadId}/manifest.pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    @Operation(summary = "The vehicle's manifest - BIÊN BẢN BÀN GIAO VẬN CHUYỂN - as a PDF (09 BR-39): trip, "
            + "plan and vehicle (type, cargo box, payload), warehouse, plate, driver, waybill (with its barcode); part 1 the "
            + "orders on the vehicle with cartons, pieces, gross kg and m3; part 2 one row per carton type (the SKU "
            + "with its packing) of each order with a subtotal; the vehicle's total and the weight the warehouse "
            + "confirms; the signature boxes of the warehouse and the driver; page 2 the cartons by LPN and label "
            + "code. A cancelled trip says so. 404 LOAD_NOT_FOUND; 403 for another warehouse's load")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    public ResponseEntity<byte[]> manifestPdf(@PathVariable UUID loadId, @AuthenticatedUser CurrentUser actor) {
        ManifestFiles.File file = manifestFiles.pdf(loadId, actor.userId());
        return pdf(file.fileName(), file.content());
    }

    @GetMapping("/{loadId}/manifest.xlsx")
    @Operation(summary = "The vehicle's manifest as a workbook (09 BR-39; only the trip's handover record has an Excel): "
            + "sheet 'Theo đơn' (order, lots, buyer, recipient, phone, address, cartons, pieces, gross kg, m3), 'Theo loại "
            + "thùng' (one row per carton type of each order) and 'Chi tiết kiện' (every carton by order, lot and "
            + "number). 404 LOAD_NOT_FOUND; 403 for another warehouse's load")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    public ResponseEntity<byte[]> manifestXlsx(@PathVariable UUID loadId) {
        ManifestFiles.File file = manifestFiles.xlsx(loadId);
        return com.stockflow.common.export.ExportResponses.xlsx(file.content(), file.fileName());
    }

    @GetMapping(value = "/{loadId}/orders/{orderId}/issue-voucher", produces = MediaType.APPLICATION_PDF_VALUE)
    @Operation(summary = "The phiếu xuất kho (Mẫu số 02 - VT, Thông tư 99/2025/TT-BTC) of one order on this vehicle as a "
            + "PDF (09 BR-38): number <load code>/<order number>, the driver as receiver, \"Xe <plate>\" as "
            + "department, one line per SKU of the cartons placed on the vehicle; the contract price, amount, total and words only for "
            + "fulfillment-issue-voucher-prices:READ, blank otherwise. 404 "
            + "LOAD_NOT_FOUND; 404 NOT_FOUND (the order has no carton on this vehicle)")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    public ResponseEntity<byte[]> issueVoucher(@PathVariable UUID loadId, @PathVariable UUID orderId,
                                               @AuthenticatedUser CurrentUser actor) {
        IssueVoucherService.Pdf file = vouchers.voucher(loadId, orderId, actor);
        return pdf(file.fileName(), file.content());
    }

    @PostMapping(value = "/{loadId}/document-pack", produces = MediaType.APPLICATION_PDF_VALUE)
    @Operation(summary = "Print the vehicle's handover document pack as ONE PDF (09 BR-37): a phiếu xuất kho per order, "
            + "the manifest, a delivery note per shipment, the loading sheet - one copy each - and record who printed "
            + "it, when and what it said (the load then answers documentPack with printId and the documents to tick). "
            + "Of a booked vehicle (a LOADING one from before the change too); after the handover it prints a copy. "
            + "Errors are the usual JSON: 404 LOAD_NOT_FOUND; 409 INVALID_LOAD_TRANSITION (planned, cancelled, no "
            + "plan), INVALID_LOAD_PLAN_TRANSITION, LOAD_EMPTY, LOAD_WAYBILL_MISSING, LOAD_DRIVER_MISSING, "
            + "LOAD_PLATE_MISSING, LABEL_REPRINT_NEEDED (details.labelCodes), LOAD_DOCUMENTS_OUTDATED (the vehicle "
            + "changed while it was drawn: print again)")
    @RequiresPermission(resource = FulfillmentResources.DISPATCH, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "dispatch-load", resourceId = "#loadId")
    public ResponseEntity<byte[]> documentPack(@PathVariable UUID loadId, @AuthenticatedUser CurrentUser actor) {
        DocumentPackService.Pdf file = documentPacks.print(loadId, actor);
        return pdf(file.fileName(), file.content());
    }

    @GetMapping("/{loadId}/scan-preview")
    @Operation(summary = "\"Thử quét\": what a code is, writing nothing (no lock, not audited): kind LPN, LABEL "
            + "(its version, whether it is the newest), WAYBILL (a waybill number in the system's layout; a wrong check "
            + "digit is 400 WAYBILL_CHECK_DIGIT_INVALID; loadCode is the load holding it) or UNKNOWN (no such carton, or of a warehouse the caller is not "
            + "assigned to), with the carton's order, number, SKU, pieces, status, shipment, the live load whose plan "
            + "places it and inThisContext (placed on this vehicle). 400 VALIDATION_FAILED for a blank code or one "
            + "over 64 characters; 404 LOAD_NOT_FOUND")
    @RequiresPermission(resource = FulfillmentResources.SHIPMENTS, action = Action.READ)
    public ApiResponse<LoadScanPreviewResponse> scanPreview(@PathVariable UUID loadId, @RequestParam String code) {
        return ApiResponse.ok(mapper.toResponse(scanPreviews.preview(loadId, code)));
    }

    @PostMapping("/{loadId}/scans")
    @Operation(summary = "Legacy - for a load scanned before 04/12/2026, removed with the scanning (nothing scans a "
            + "parcel onto a vehicle any more; \"Thử quét\" is GET .../scan-preview). Scan a parcel onto the vehicle "
            + "by its label code; the same scanId again answers as before. "
            + "404 PACKAGE_NOT_FOUND; 409 PACKAGE_NOT_IN_LOAD, PACKAGE_ALREADY_LOADED, PACKAGE_NOT_READY, "
            + "PACKAGE_UNLOAD_PENDING, LOAD_SCAN_ID_CONFLICT, INVALID_LOAD_TRANSITION")
    @RequiresPermission(resource = FulfillmentResources.DISPATCH, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "dispatch-load", resourceId = "#loadId")
    public ApiResponse<LoadResponse> scan(@PathVariable UUID loadId, @Valid @RequestBody LoadScanRequest request,
                                          @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(dispatching.scan(loadId, request.scanId(), request.packageCode(),
                actor)));
    }

    @DeleteMapping("/{loadId}/scans/{packageId}")
    @Operation(summary = "Legacy (scanning is removed): take a scanned parcel off the vehicle again before the handover")
    @RequiresPermission(resource = FulfillmentResources.DISPATCH, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "dispatch-load", resourceId = "#loadId")
    public ApiResponse<LoadResponse> unscan(@PathVariable UUID loadId, @PathVariable UUID packageId,
                                            @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(dispatching.unscan(loadId, packageId, actor)));
    }

    @PutMapping("/{loadId}/driver")
    @Operation(summary = "Record the driver's name (and phone) on a booked or loading vehicle booked before the booking "
            + "asked for the driver. The driver only. 409 INVALID_LOAD_TRANSITION (no vehicle booked, cancelled, or the "
            + "vehicle left)")
    @RequiresPermission(resource = FulfillmentResources.DISPATCH, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "dispatch-load", resourceId = "#loadId",
            details = "{driverName: #request.driverName()}")
    public ApiResponse<LoadResponse> recordDriver(@PathVariable UUID loadId, @Valid @RequestBody DriverRequest request,
                                                  @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(dispatching.recordDriver(loadId,
                new Dispatching.DriverEntry(request.driverName(), request.driverPhone()), actor)));
    }

    @PostMapping("/{loadId}/handover")
    @Operation(summary = "Confirm the handover of a load plan's vehicle by its documents (09 §4.2 step 8): the pack was "
            + "printed (POST .../document-pack), every document of that print is ticked (confirmedDocuments = the keys "
            + "of documentPack.documents), nobody scans a parcel. One transaction: DISPATCHED, the vehicle's "
            + "left-behind parcels split into a new shipment, a shipment HANDED_OVER at its last vehicle, the order "
            + "PARTIALLY_FULFILLED / SHIPPED, the plan DISPATCHED with the last vehicle. A booked vehicle (or a LOADING "
            + "one from before the change); again: answered as it is. 409 INVALID_LOAD_TRANSITION, OPTIMISTIC_LOCK, "
            + "LOAD_UNLOAD_PENDING, LOAD_WAYBILL_MISSING, LOAD_DRIVER_MISSING, LOAD_PLATE_MISSING, LOAD_EMPTY, "
            + "LOAD_DOCUMENTS_NOT_PRINTED, LOAD_DOCUMENTS_OUTDATED (details.printedAt), LOAD_DOCUMENTS_NOT_CONFIRMED "
            + "(details.missing), LABEL_REPRINT_NEEDED (details.labelCodes), ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED, "
            + "ORDER_BALANCE_NOT_PAID / LOAD_HANDOVER_BLOCKED (an unpaid installment before delivery blocks it; "
            + "details.orders), ORDER_INVALID_TRANSITION (on hold); a delivery window not open yet is no condition "
            + "and no warning")
    @RequiresPermission(resource = FulfillmentResources.DISPATCH, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "dispatch-load", resourceId = "#loadId")
    public ApiResponse<LoadResponse> handOver(@PathVariable UUID loadId, @Valid @RequestBody HandoverRequest request,
                                              @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(dispatching.handOver(loadId, new Dispatching.Handover(
                request.version(), request.printId(), request.confirmedDocuments(), request.note()), actor)));
    }

    @PostMapping("/{loadId}/shipment-removals")
    @Operation(summary = "\"Gỡ lô khỏi xe\" (09 BR-40): take shipments off a BOOKED vehicle of a confirmed plan before "
            + "its handover, without calling the vehicle off: each shipment leaves the vehicle and the plan "
            + "(REMOVED_FROM_VEHICLE), its cartons wait at the dispatch area for another plan, only this vehicle's "
            + "layout is recalculated, the booking and the status stay, the document pack becomes outdated (print it "
            + "again). Answers the same load. 400 VALIDATION_FAILED (a shipment not on the manifest, or every "
            + "shipment of the vehicle: cancel the booking or drop the vehicle instead); 404 LOAD_NOT_FOUND; 409 "
            + "INVALID_LOAD_TRANSITION (not booked), INVALID_LOAD_PLAN_TRANSITION, LOAD_REMOVAL_SPLITS_SHIPMENT (a "
            + "shipment with parcels on another vehicle), LOAD_PLAN_RELAYOUT_INCOMPLETE, "
            + "ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED (an order that may not ship in parts: take off every lot of it, or "
            + "let Sales allow partial shipment; nothing is changed), OPTIMISTIC_LOCK (the load or its plan changed)")
    @RequiresPermission(resource = FulfillmentResources.DISPATCH, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "dispatch-load", resourceId = "#loadId",
            details = "{shipmentIds: #request.shipmentIds(), note: #request.note()}")
    public ApiResponse<LoadResponse> removeShipments(@PathVariable UUID loadId,
            @Valid @RequestBody ShipmentRemovalRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(dispatching.removeShipments(loadId,
                new Dispatching.ShipmentRemoval(request.expectedVersion(), request.shipmentIds(), request.note()),
                actor)));
    }

    /** A PDF to save: an attachment, never cached (the papers carry customers' names and addresses). */
    private static ResponseEntity<byte[]> pdf(String fileName, byte[] content) {
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(fileName).build()
                        .toString())
                .body(content);
    }

    // ---- a load plan's vehicle (SCRUM-392; 09 §4.2 step 5) --------------------------------------------------------

    @PostMapping("/{loadId}/booking")
    @Operation(summary = "A confirmed load plan's vehicle booked outside the system and declared here (no carrier is "
            + "named): PLANNED -> VEHICLE_BOOKED; again before loading replaces the booking. vehiclePlate, driverName, "
            + "driverPhone and agreedPrice (whole VND excluding VAT) are required (400 VALIDATION_FAILED), note is "
            + "optional. The system makes the waybill number here (once; a vehicle booked again keeps it): the answer's "
            + "waybillNo, with the vehicle type, cargo box (mm) and payload of the plan in vehicle. 409 "
            + "INVALID_LOAD_TRANSITION (loading started), INVALID_LOAD_PLAN_TRANSITION (plan not CONFIRMED)")
    @RequiresPermission(resource = FulfillmentResources.DISPATCH, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "dispatch-load", resourceId = "#loadId")
    public ApiResponse<LoadResponse> book(@PathVariable UUID loadId, @Valid @RequestBody BookingRequest request,
                                          @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(dispatching.book(loadId, new Dispatching.Booking(
                request.vehiclePlate(), request.driverName(), request.driverPhone(), request.agreedPrice(),
                request.note()), actor)));
    }

    @PostMapping("/{loadId}/booking-cancellation")
    @Operation(summary = "The booking fell through before loading: back to PLANNED with the reason, to book again (the "
            + "vehicle booked outside the system is cancelled there by the warehouse). 409 INVALID_LOAD_TRANSITION "
            + "once loading started")
    @RequiresPermission(resource = FulfillmentResources.DISPATCH, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "dispatch-load", resourceId = "#loadId")
    public ApiResponse<LoadResponse> cancelBooking(@PathVariable UUID loadId,
            @Valid @RequestBody CancelLoadRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(dispatching.cancelBooking(loadId, request.reason(), actor)));
    }

    @PostMapping("/{loadId}/tracking-milestones")
    @Operation(summary = "09 §4.5 (decision 2026-12-02): a milestone of the journey the carrier told the warehouse about "
            + "- PICKED_UP or IN_TRANSIT - at the time it gave, on a vehicle that left. Each once per load, never "
            + "changed; it moves no shipment or order. 400 VALIDATION_FAILED (unknown milestone, reportedAt before the "
            + "vehicle left or in the future); 404 LOAD_NOT_FOUND; 409 TRACKING_MILESTONE_LOAD_NOT_DISPATCHED, "
            + "TRACKING_MILESTONE_ALREADY_RECORDED")
    @RequiresPermission(resource = FulfillmentResources.TRACKING_MILESTONES, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "dispatch-load", resourceId = "#loadId")
    public ApiResponse<LoadResponse> recordTrackingMilestone(@PathVariable UUID loadId,
            @Valid @RequestBody TrackingMilestoneRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(dispatching.recordTrackingMilestone(loadId,
                new Dispatching.TrackingMilestoneEntry(request.milestone(), request.reportedAt()), actor)));
    }

    @PostMapping("/{loadId}/loading-start")
    @Operation(summary = "Legacy (removed with the loading step, decision 04/12/2026: the handover does what this did): "
            + "the booked vehicle arrived: LOADING - the plan can no longer be reopened or cancelled the plain way "
            + "(BR-14; only the controlled cancellation). 409 INVALID_LOAD_TRANSITION (not booked), "
            + "INVALID_LOAD_PLAN_TRANSITION")
    @RequiresPermission(resource = FulfillmentResources.DISPATCH, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "dispatch-load", resourceId = "#loadId")
    public ApiResponse<LoadResponse> startLoading(@PathVariable UUID loadId, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(dispatching.startLoading(loadId, actor)));
    }

    @PostMapping("/{loadId}/unloads")
    @Operation(summary = "A parcel taken off the vehicle (scanned off): one of a cancelled order, or one of a vehicle "
            + "called off under control (also on the CANCELLED load); with nothing left to carry the vehicle is called "
            + "off. 404 PACKAGE_NOT_FOUND; 409 PACKAGE_NOT_IN_LOAD")
    @RequiresPermission(resource = FulfillmentResources.DISPATCH, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "dispatch-load", resourceId = "#loadId")
    public ApiResponse<LoadResponse> unload(@PathVariable UUID loadId, @Valid @RequestBody UnloadRequest request,
                                            @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(dispatching.unload(loadId, request.packageCode(), actor)));
    }

    @PostMapping("/{loadId}/controlled-cancellation")
    @Operation(summary = "Call off ONE load-plan vehicle that is being loaded (a broken or wrong truck) under control "
            + "(SCRUM-474, 09 BR-14): its load is CANCELLED at once with the reason code (XE_HONG, SAI_XE, "
            + "KIEN_KHONG_VUA, KHAC) and note, its scanned parcels stay locked until each is scanned off "
            + "(POST .../unloads) or confirmed off (POST .../unload-overrides), and a PLANNED load with the same layout "
            + "and manifest replaces it, to book with another truck; the plan and its other vehicles carry on. "
            + "removedShipmentIds (09 §4.2 step 9): shipments taken off with it leave the plan (REMOVED_FROM_VEHICLE) "
            + "and the replacement carries the rest on a layout recalculated for this vehicle - none when nothing is "
            + "left. 409 INVALID_LOAD_TRANSITION (not LOADING), INVALID_LOAD_PLAN_TRANSITION, "
            + "LOAD_REMOVAL_SPLITS_SHIPMENT, LOAD_PLAN_RELAYOUT_INCOMPLETE, ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED; 400 "
            + "VALIDATION_FAILED. Again: answered as it is")
    @RequiresPermission(resource = FulfillmentResources.CONTROLLED_CANCELLATIONS, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "dispatch-load", resourceId = "#loadId")
    public ApiResponse<ControlledCancelResponse> cancelControlled(@PathVariable UUID loadId,
            @Valid @RequestBody ControlledCancelRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(dispatching.cancelControlled(loadId, request.reasonCode(),
                request.note(), request.removedShipmentIds(), actor)));
    }

    @PostMapping("/{loadId}/plan-removal")
    @Operation(summary = "Drop a load-plan vehicle that has not loaded (its load still PLANNED, no truck booked) from its "
            + "confirmed plan once every other vehicle of the plan left (SCRUM-474, UNLOAD-DROP): its load is CANCELLED "
            + "with the reason code (XE_HONG, SAI_XE, KIEN_KHONG_VUA, KHAC) and note (required), the vehicle leaves the "
            + "plan, the parcels placed on it wait for a new plan and the plan is DISPATCHED. 409 "
            + "INVALID_LOAD_TRANSITION (not PLANNED), INVALID_LOAD_PLAN_TRANSITION, "
            + "LOAD_PLAN_OTHER_VEHICLES_NOT_LEFT, LOAD_PLAN_VEHICLE_SHARES_ORDER; 400 VALIDATION_FAILED. Again: "
            + "answered as it is")
    @RequiresPermission(resource = FulfillmentResources.CONTROLLED_CANCELLATIONS, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "dispatch-load", resourceId = "#loadId")
    public ApiResponse<LoadResponse> removeFromPlan(@PathVariable UUID loadId,
            @Valid @RequestBody ControlledCancelRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(dispatching.removeFromPlan(loadId, request.reasonCode(),
                request.note(), actor)));
    }

    @PostMapping("/{loadId}/unload-overrides")
    @Operation(summary = "A parcel still to unload confirmed off the vehicle WITHOUT a scan because its label is "
            + "damaged (SCRUM-474, UNLOAD-DESIGN point 5): who, when and the note stay on record. 404 "
            + "PACKAGE_NOT_FOUND; 409 PACKAGE_NOT_IN_LOAD (not to be unloaded from this load)")
    @RequiresPermission(resource = FulfillmentResources.CONTROLLED_CANCELLATIONS, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "dispatch-load", resourceId = "#loadId")
    public ApiResponse<LoadResponse> overrideUnload(@PathVariable UUID loadId,
            @Valid @RequestBody UnloadOverrideRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(mapper.toResponse(dispatching.overrideUnload(loadId, request.packageId(), request.note(),
                actor)));
    }
}
