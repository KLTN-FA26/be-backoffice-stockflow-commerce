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
import com.stockflow.fulfillment.internal.controller.dto.ControlledPlanCancelRequest;
import com.stockflow.fulfillment.internal.controller.dto.CreateLoadPlanRequest;
import com.stockflow.fulfillment.internal.controller.dto.LoadPlacementsRequest;
import com.stockflow.fulfillment.internal.controller.dto.LoadPlanInputsRequest;
import com.stockflow.fulfillment.internal.controller.dto.LoadPlanPreviewRequest;
import com.stockflow.fulfillment.internal.controller.dto.LoadPlanReasonRequest;
import com.stockflow.fulfillment.internal.controller.dto.LoadPlanVersionRequest;
import com.stockflow.fulfillment.internal.controller.dto.VehicleRecalculationRequest;
import com.stockflow.fulfillment.internal.domain.loadplanning.Layout;
import com.stockflow.fulfillment.internal.service.LoadPlans;
import com.stockflow.fulfillment.internal.service.LoadingSheetService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Load planning of full-truckload shipping (SCRUM-287 PR D / SCRUM-391; kltn-docs 09 §4.2, §5, BR-09..BR-15).
 * {@code fulfillment-load-plans}: READ to look, CREATE to start a plan, UPDATE for every
 * step after - seeded for warehouse staff (09 §2 Dispatch Staff) and the warehouse manager. Every call is limited to the
 * caller's warehouses. Each change sends the plan's {@code expectedVersion}; another one is 409 OPTIMISTIC_LOCK.
 *
 * <p>Calculating replaces a stored layout, manual edits included, so once a plan has vehicles the web shows a
 * calculation first and stores it only when the dispatcher accepts it (XEP-THU, owner decision 04/12/2026): the four
 * {@code previews} calls. {@code /calculation}, {@code /vehicles/{seq}/recalculation} and {@code PUT /inputs} still store
 * at once and are unchanged.</p>
 *
 * <p>The layout is the {@code Layout} contract of the 3D viewer (FE #71): mm, x across, y up, z toward the door,
 * origin the inner-left floor corner by the front wall.</p>
 */
@RestController
@RequestMapping("/api/v1/fulfillment")
@Tag(name = "Fulfillment - load planning")
class LoadPlanController {

    private final LoadPlans loadPlans;
    private final LoadingSheetService loadingSheets;

    LoadPlanController(LoadPlans loadPlans, LoadingSheetService loadingSheets) {
        this.loadPlans = loadPlans;
        this.loadingSheets = loadingSheets;
    }

    @GetMapping("/load-plan-candidates")
    @Operation(summary = "Full-truckload shipments of the warehouse waiting for dispatch, whole, with the packages no "
            + "other live plan holds (sizes in mm, weight, rotatable, kit); loadPlanId counts that plan's own as free. "
            + "sourceType may only be ORDER (or left out). Each carries customerId, deliveryKey and "
            + "deliveryAddressLine (VC-13); with loadPlanId of a plan created while consolidation was off that holds "
            + "shipments, only that plan's delivery key is offered")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.READ)
    public ApiResponse<List<LoadPlans.CandidateShipment>> candidates(@RequestParam UUID warehouseId,
                                                                     @RequestParam(required = false) UUID loadPlanId,
                                                                     @RequestParam(required = false) String sourceType) {
        return ApiResponse.ok(loadPlans.candidates(warehouseId, loadPlanId, sourceType));
    }

    @PostMapping("/load-plans")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Start a load plan (DRAFT), optionally with its shipments, vehicle types and mode; "
            + "idempotent by requestId; sourceType may only be ORDER (or left out). 409 "
            + "LOAD_PLAN_PACKAGE_TAKEN, SHIPMENT_STATE_CONFLICT, SHIPMENT_NOT_FOR_LOAD, VEHICLE_TYPE_INACTIVE, "
            + "LOAD_PLAN_CONSOLIDATION_OFF (VC-13: the plan keeps the consolidation switch as it stands now; off, a "
            + "second customer or address is refused, field shipmentIds naming its first shipment); "
            + "422 LOAD_PLAN_PACKAGE_UNMEASURED")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.CREATE)
    @Auditable(action = AuditAction.CREATE, resourceType = "load-plan", resourceId = "#result?.data()?.loadPlanId()")
    public ApiResponse<LoadPlans.PlanDetail> create(@Valid @RequestBody CreateLoadPlanRequest request,
                                                    @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(loadPlans.create(new LoadPlans.CreatePlan(request.requestId(), request.warehouseId(),
                request.shipmentIds(), request.vehicleTypeIds(), request.selectionMode(), request.note(),
                request.sourceType(), request.fillOrderLineIds()), actor));
    }

    @GetMapping("/load-plans")
    @Operation(summary = "Load plans of the caller's warehouses, changed last first; status DRAFT, PLANNED, CONFIRMED, "
            + "DISPATCHED, CANCELLED; search in the code")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.READ)
    public ApiResponse<PageResponse<LoadPlans.PlanRow>> list(@RequestParam(required = false) UUID warehouseId,
            @RequestParam(required = false) String status, @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "0") int page, @RequestParam(required = false) Integer size) {
        return ApiResponse.ok(loadPlans.list(warehouseId, status, search, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size));
    }

    @GetMapping("/load-plans/{loadPlanId}")
    @Operation(summary = "A load plan: shipments, vehicle types, vehicles (fill, dispatch load), packages with their "
            + "vehicle or unplaced reason, acknowledgement; 404 LOAD_PLAN_NOT_FOUND")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.READ)
    public ApiResponse<LoadPlans.PlanDetail> get(@PathVariable UUID loadPlanId) {
        return ApiResponse.ok(loadPlans.get(loadPlanId));
    }

    @PutMapping("/load-plans/{loadPlanId}/inputs")
    @Operation(summary = "Replace the shipments (whole), vehicle types and mode; PLANNED goes back to DRAFT (09 §5). "
            + "409 OPTIMISTIC_LOCK, INVALID_LOAD_PLAN_TRANSITION, LOAD_PLAN_PACKAGE_TAKEN, LOAD_PLAN_CONSOLIDATION_OFF "
            + "(a plan created while consolidation was off takes one customer to one address). Saves at once: once the "
            + "plan has vehicles the web changes inputs through a preview (POST .../previews with inputs, XEP-THU)")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "load-plan", resourceId = "#loadPlanId")
    public ApiResponse<LoadPlans.PlanDetail> setInputs(@PathVariable UUID loadPlanId,
            @Valid @RequestBody LoadPlanInputsRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(loadPlans.setInputs(loadPlanId, new LoadPlans.Inputs(request.expectedVersion(),
                request.shipmentIds(), request.vehicleTypeIds(), request.selectionMode(), request.fillOrderLineIds()),
                actor));
    }

    @PostMapping("/load-plans/{loadPlanId}/shipments/{shipmentId}/removal")
    @Operation(summary = "Take one whole shipment out of a PLANNED plan (09 §4.2 step 9): its packages go back to the "
            + "dispatch area, only the vehicles that carried them wait to be recalculated; the plan stays PLANNED. "
            + "404 LOAD_PLAN_SHIPMENT_NOT_IN_PLAN; 409 INVALID_LOAD_PLAN_TRANSITION (reopen a confirmed plan first), "
            + "OPTIMISTIC_LOCK")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "load-plan", resourceId = "#loadPlanId")
    public ApiResponse<LoadPlans.PlanDetail> removeShipment(@PathVariable UUID loadPlanId, @PathVariable UUID shipmentId,
            @Valid @RequestBody LoadPlanVersionRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(loadPlans.removeShipment(loadPlanId, shipmentId, request.expectedVersion(), actor));
    }

    @PostMapping("/load-plans/{loadPlanId}/calculation")
    @Operation(summary = "Run the planner over the whole plan (synchronous, capped by the solver budget) and store "
            + "the vehicles and placements: PLANNED. 409 LOAD_PLAN_EMPTY, VEHICLE_TYPE_INACTIVE. Saves at once and "
            + "replaces the stored layout: the web uses it for a plan with no vehicle yet and goes through a preview "
            + "(POST .../previews, XEP-THU) once the plan has vehicles")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "load-plan", resourceId = "#loadPlanId")
    public ApiResponse<LoadPlans.PlanDetail> calculate(@PathVariable UUID loadPlanId,
            @Valid @RequestBody LoadPlanVersionRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(loadPlans.calculate(loadPlanId, request.expectedVersion(), actor));
    }

    @GetMapping("/load-plans/{loadPlanId}/layouts")
    @Operation(summary = "The Layout of every vehicle of the plan, in seq order (one colour map for the whole plan)")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.READ)
    public ApiResponse<List<Layout>> layouts(@PathVariable UUID loadPlanId) {
        return ApiResponse.ok(loadPlans.layouts(loadPlanId));
    }

    @GetMapping("/load-plans/{loadPlanId}/vehicles/{seq}/layout")
    @Operation(summary = "One vehicle's Layout for the 3D viewer (FE #71 contract); 404 LOAD_PLAN_VEHICLE_NOT_FOUND")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.READ)
    public ApiResponse<Layout> layout(@PathVariable UUID loadPlanId, @PathVariable int seq) {
        return ApiResponse.ok(loadPlans.layout(loadPlanId, seq));
    }

    @GetMapping(value = "/load-plans/{loadPlanId}/vehicles/{seq}/loading-sheet.pdf",
            produces = MediaType.APPLICATION_PDF_VALUE)
    @Operation(summary = "One vehicle's loading sheet as a PDF (09 §4.2 step 5): plan, dispatch load, vehicle type, "
            + "warehouse, trip code, the assigned plate and driver (a waybill of before); packages, volume and weight fill; the "
            + "placements drawn to scale from above and from the left side; the packages in loading order with LPN, "
            + "order, SKU, size, weight, position and orientation. Any plan status (an unconfirmed or cancelled plan "
            + "says so on the sheet); 404 LOAD_PLAN_NOT_FOUND, LOAD_PLAN_VEHICLE_NOT_FOUND; 403 for another warehouse's "
            + "plan")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.READ)
    public ResponseEntity<byte[]> loadingSheet(@PathVariable UUID loadPlanId, @PathVariable int seq) {
        LoadingSheetService.Pdf pdf = loadingSheets.loadingSheet(loadPlanId, seq);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(pdf.fileName())
                        .build().toString())
                .body(pdf.content());
    }

    @PutMapping("/load-plans/{loadPlanId}/placements")
    @Operation(summary = "Manual edit of the whole plan, all or nothing (BR-11): every vehicle with its boxes, and the "
            + "tray. 422 PLACEMENT_RULE_VIOLATION with fieldErrors [{field: ref, code: rule}] (OUT_OF_BOUNDS, OVERLAP, "
            + "UNSUPPORTED, OVERWEIGHT, ROTATION_NOT_ALLOWED, GUSSET, DOOR, KIT_SPLIT); 400 VALIDATION_FAILED when the "
            + "edit does not list every package exactly once")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "load-plan", resourceId = "#loadPlanId")
    public ApiResponse<LoadPlans.PlanDetail> editPlacements(@PathVariable UUID loadPlanId,
            @Valid @RequestBody LoadPlacementsRequest request, @AuthenticatedUser CurrentUser actor) {
        List<LoadPlans.VehicleBoxes> vehicles = request.vehicles().stream().map(v -> new LoadPlans.VehicleBoxes(
                v.seq(), v.boxes().stream().map(b -> new LoadPlans.BoxPosition(b.ref(), b.xMm(), b.yMm(), b.zMm(),
                        b.wMm(), b.hMm(), b.dMm(), b.orientation())).toList())).toList();
        return ApiResponse.ok(loadPlans.editPlacements(loadPlanId, new LoadPlans.PlacementEdit(
                request.expectedVersion(), vehicles, request.tray()), actor));
    }

    @PostMapping("/load-plans/{loadPlanId}/vehicles/{seq}/recalculation")
    @Operation(summary = "Re-solve one vehicle with its packages and, optionally, packages from the tray; what does not "
            + "fit goes to the tray. 409 INVALID_LOAD_PLAN_TRANSITION; 404 LOAD_PLAN_VEHICLE_NOT_FOUND. Saves at once "
            + "and replaces that vehicle's layout: the web goes through a preview (POST .../vehicles/{seq}/previews, "
            + "XEP-THU)")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "load-plan", resourceId = "#loadPlanId")
    public ApiResponse<LoadPlans.PlanDetail> recalculateVehicle(@PathVariable UUID loadPlanId, @PathVariable int seq,
            @Valid @RequestBody VehicleRecalculationRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(loadPlans.recalculateVehicle(loadPlanId, seq, request.expectedVersion(),
                request.addPackageIds(), actor));
    }

    @PostMapping("/load-plans/{loadPlanId}/previews")
    @Operation(summary = "Calculate the whole plan and show the result without saving it (XEP-THU, \"tính thử rồi mới "
            + "lưu\"). DRAFT or PLANNED. Without inputs: the plan as it is (kind PLAN). With inputs {shipmentIds, "
            + "vehicleTypeIds, selectionMode, fillOrderLineIds}: its shipments, vehicle types and mode changed too, "
            + "checked exactly as PUT .../inputs checks them (kind PLAN_WITH_INPUTS). Returns previewId, kind, "
            + "baseVersion (the plan's version it was calculated on), expiresAt (30 minutes), plan (a PlanDetail as it "
            + "would be saved: status PLANNED, version = baseVersion, vehicles' loadPlanVehicleId throwaway, load null) "
            + "and layouts (every vehicle of that plan). Changes nothing: the plan, its version, vehicles, parcels and "
            + "carton measures stay as they were until POST .../previews/{previewId}/acceptance. One live preview "
            + "per plan and user: a new one replaces the user's older. 409 OPTIMISTIC_LOCK (also if the plan changed "
            + "while it was calculated), INVALID_LOAD_PLAN_TRANSITION, LOAD_PLAN_EMPTY, VEHICLE_TYPE_INACTIVE, and "
            + "with inputs those of PUT .../inputs (LOAD_PLAN_PACKAGE_TAKEN, SHIPMENT_STATE_CONFLICT, "
            + "LOAD_PLAN_CONSOLIDATION_OFF); 422 LOAD_PLAN_PACKAGE_UNMEASURED")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.UPDATE)
    public ApiResponse<LoadPlans.Preview> previewCalculation(@PathVariable UUID loadPlanId,
            @Valid @RequestBody LoadPlanPreviewRequest request, @AuthenticatedUser CurrentUser actor) {
        var inputs = request.inputs() == null ? null : new LoadPlans.Inputs(request.expectedVersion(),
                request.inputs().shipmentIds(), request.inputs().vehicleTypeIds(), request.inputs().selectionMode(),
                request.inputs().fillOrderLineIds());
        return ApiResponse.ok(loadPlans.previewCalculation(loadPlanId, request.expectedVersion(), inputs, actor));
    }

    @PostMapping("/load-plans/{loadPlanId}/vehicles/{seq}/previews")
    @Operation(summary = "Solve one vehicle again with its packages and, optionally, packages from the tray, and show "
            + "the result without saving it (XEP-THU; kind VEHICLE, vehicleSeq set). PLANNED only. The Preview's plan "
            + "and layouts are the whole plan with that vehicle replaced; what does not fit goes to the tray. Changes "
            + "nothing until POST .../previews/{previewId}/acceptance. One live preview per plan and user. 409 "
            + "INVALID_LOAD_PLAN_TRANSITION, OPTIMISTIC_LOCK; 404 LOAD_PLAN_VEHICLE_NOT_FOUND; 400 VALIDATION_FAILED "
            + "(a package not on the tray)")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.UPDATE)
    public ApiResponse<LoadPlans.Preview> previewVehicle(@PathVariable UUID loadPlanId, @PathVariable int seq,
            @Valid @RequestBody VehicleRecalculationRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(loadPlans.previewVehicle(loadPlanId, seq, request.expectedVersion(),
                request.addPackageIds(), actor));
    }

    @PostMapping("/load-plans/{loadPlanId}/previews/{previewId}/acceptance")
    @Operation(summary = "Save a preview (\"Lưu kết quả này\", XEP-THU): stores exactly the layout the preview showed, "
            + "applying its inputs first when it had any, and answers the PlanDetail now saved (PLANNED). Only the user "
            + "who calculated it, only while the plan is still at the version it was calculated on (send expectedVersion "
            + "= the preview's baseVersion), within the 30 minutes. The preview is gone afterwards. Audited (TRANSITION) "
            + "with the preview id, kind, vehicle, and the vehicle and unplaced counts. 404 LOAD_PLAN_PREVIEW_NOT_FOUND "
            + "(expired, discarded, already saved, another plan's or user's); 409 OPTIMISTIC_LOCK, "
            + "LOAD_PLAN_PREVIEW_STALE (the plan is no longer what was calculated), VEHICLE_TYPE_INACTIVE, and for a "
            + "preview with inputs those of PUT .../inputs (LOAD_PLAN_PACKAGE_TAKEN, SHIPMENT_STATE_CONFLICT)")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.UPDATE)
    public ApiResponse<LoadPlans.PlanDetail> acceptPreview(@PathVariable UUID loadPlanId,
            @PathVariable UUID previewId, @Valid @RequestBody LoadPlanVersionRequest request,
            @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(loadPlans.acceptPreview(loadPlanId, previewId, request.expectedVersion(), actor).plan());
    }

    @DeleteMapping("/load-plans/{loadPlanId}/previews/{previewId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Throw a preview away (\"Bỏ, giữ bản cũ\", XEP-THU): 204, also when it is gone already or is "
            + "not the caller's (nothing is touched then). The plan is not changed. 404 LOAD_PLAN_NOT_FOUND only for "
            + "a plan that does not exist")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.UPDATE)
    public void discardPreview(@PathVariable UUID loadPlanId, @PathVariable UUID previewId,
            @AuthenticatedUser CurrentUser actor) {
        loadPlans.discardPreview(loadPlanId, previewId, actor);
    }

    @PostMapping("/load-plans/{loadPlanId}/unplaced-acknowledgement")
    @Operation(summary = "Accept that the unplaced packages stay at the dispatch area (BR-13). 409 "
            + "ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED (LP-4); 422 PLACEMENT_RULE_VIOLATION KIT_SPLIT")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.UPDATE)
    @Auditable(action = AuditAction.UPDATE, resourceType = "load-plan", resourceId = "#loadPlanId")
    public ApiResponse<LoadPlans.PlanDetail> acknowledgeUnplaced(@PathVariable UUID loadPlanId,
            @Valid @RequestBody LoadPlanVersionRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(loadPlans.acknowledgeUnplaced(loadPlanId, request.expectedVersion(), request.note(),
                actor));
    }

    @PostMapping("/load-plans/{loadPlanId}/confirmation")
    @Operation(summary = "Confirm: lock the packages and layout; unplaced ones go back to the dispatch area; one "
            + "PLANNED dispatch load (trip) per vehicle, each with its trip code <company>-<warehouse>-<YYMMDD>-<seq>-<check "
            + "digit> (09 BR-24). 409 LOAD_PLAN_UNPLACED_NOT_ACKNOWLEDGED (BR-13), "
            + "ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED (LP-4), LOAD_PLAN_EMPTY, SHIPMENT_STATE_CONFLICT")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "load-plan", resourceId = "#loadPlanId")
    public ApiResponse<LoadPlans.PlanDetail> confirm(@PathVariable UUID loadPlanId,
            @Valid @RequestBody LoadPlanVersionRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(loadPlans.confirm(loadPlanId, request.expectedVersion(), actor));
    }

    @PostMapping("/load-plans/{loadPlanId}/reopening")
    @Operation(summary = "Back to PLANNED while no vehicle loads (BR-14); its dispatch loads, assigned ones included, are "
            + "cancelled with the reason (LP-11). 409 LOAD_PLAN_LOADING_STARTED")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "load-plan", resourceId = "#loadPlanId")
    public ApiResponse<LoadPlans.PlanDetail> reopen(@PathVariable UUID loadPlanId,
            @Valid @RequestBody LoadPlanReasonRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(loadPlans.reopen(loadPlanId, request.expectedVersion(), request.reason(), actor));
    }

    @PostMapping("/load-plans/{loadPlanId}/cancellation")
    @Operation(summary = "Cancel while no vehicle loads (BR-14): packages back to the dispatch area, dispatch loads "
            + "cancelled. 409 LOAD_PLAN_LOADING_STARTED (once a vehicle was handed over, or one is LOADING from before 04/12/2026: the controlled-cancellation)")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "load-plan", resourceId = "#loadPlanId")
    public ApiResponse<LoadPlans.PlanDetail> cancel(@PathVariable UUID loadPlanId,
            @Valid @RequestBody LoadPlanReasonRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(loadPlans.cancel(loadPlanId, request.expectedVersion(), request.reason(), actor));
    }

    @PostMapping("/load-plans/{loadPlanId}/controlled-cancellation")
    @Operation(summary = "Cancel the WHOLE plan after loading started, under control (SCRUM-474, 09 BR-14): CANCELLED at "
            + "once with the reason code (XE_HONG, SAI_XE, KIEN_KHONG_VUA, KHAC) and note; the vehicles being loaded "
            + "are cancelled with their scanned parcels locked until each is scanned off (POST /loads/{id}/unloads) or "
            + "confirmed off by a warehouse manager; never a reopening. 409 LOAD_PLAN_VEHICLE_DISPATCHED (a vehicle "
            + "already left: cancel the others one by one), INVALID_LOAD_PLAN_TRANSITION (not CONFIRMED), "
            + "OPTIMISTIC_LOCK; 400 VALIDATION_FAILED. Again: answered as it is")
    @RequiresPermission(resource = FulfillmentResources.CONTROLLED_CANCELLATIONS, action = Action.UPDATE)
    @Auditable(action = AuditAction.TRANSITION, resourceType = "load-plan", resourceId = "#loadPlanId")
    public ApiResponse<LoadPlans.PlanDetail> cancelControlled(@PathVariable UUID loadPlanId,
            @Valid @RequestBody ControlledPlanCancelRequest request, @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(loadPlans.cancelControlled(loadPlanId, request.expectedVersion(), request.reasonCode(),
                request.note(), actor));
    }

    @GetMapping("/load-plans/{loadPlanId}/reconciliation")
    @Operation(summary = "Piece check: packages in = placed + unplaced, for the plan, per shipment and per order; "
            + "vsEstimate stays null until the estimate is built (PR EST)")
    @RequiresPermission(resource = FulfillmentResources.LOAD_PLANS, action = Action.READ)
    public ApiResponse<LoadPlans.Reconciliation> reconciliation(@PathVariable UUID loadPlanId) {
        return ApiResponse.ok(loadPlans.reconciliation(loadPlanId));
    }
}
