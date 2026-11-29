package com.stockflow.fulfillment.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.fulfillment.internal.controller.dto.LoadEstimateOrderState;
import com.stockflow.fulfillment.internal.controller.dto.LoadEstimateRequest;
import com.stockflow.fulfillment.internal.controller.dto.LoadEstimateResponse;
import com.stockflow.fulfillment.internal.controller.dto.TrialLoadEstimateRequest;
import com.stockflow.fulfillment.internal.controller.dto.TrialLoadEstimateResponse;
import com.stockflow.fulfillment.internal.service.LoadEstimates;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * The advisory load estimate of full-truckload load planning (SCRUM-287 PR EST; design v2 §5, LP2-1): how an order's
 * remaining units would load before anything is packed - from confirmation (the release dialog) until it shipped. It never confirms a plan or books a vehicle. {@code
 * fulfillment-load-estimates:CREATE} to estimate, {@code :READ} to read one - the warehouse manager's, no longer Sales'
 * (role screens §5); every call is limited to the caller's warehouses. An order's estimate is read against the
 * warehouse the order ships from now: the current estimate and the order state are scoped by the order's shipping
 * warehouse, so the manager of the warehouse an order moved to is told "none" or "stale", never refused because of the
 * old warehouse's estimate (W-4, W-5). {@code POST /trial} (LP2-9) loads a pasted box list the same way and stores
 * nothing; it has no source, so no warehouse to limit it by, and {@code :CREATE} alone allows it.
 */
@RestController
@RequestMapping("/api/v1/fulfillment/load-estimates")
@Tag(name = "Fulfillment - load planning")
class LoadEstimateController {

    private final LoadEstimates estimates;
    private final LoadEstimateWebMapper mapper;

    LoadEstimateController(LoadEstimates estimates, LoadEstimateWebMapper mapper) {
        this.estimates = estimates;
        this.mapper = mapper;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Estimate how an order's remaining units load (advisory; synchronous within the solver "
            + "budget) and make it the source's current estimate - or, with sources[0].deliveryBatchId, how one delivery "
            + "batch's units load, the batch's current estimate beside the whole order's (404 DELIVERY_BATCH_NOT_FOUND "
            + "for a batch not of the order, 409 LOAD_ESTIMATE_BATCH_NOT_ELIGIBLE unless AWAITING_STOCK or READY). The "
            + "order must have its shipping warehouse (409 LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN). Lines without size or "
            + "weight are listed in missing (incomplete=true). 400 VALIDATION_FAILED, 404, 409 LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE / VEHICLE_TYPE_INACTIVE, 422 "
            + "LOAD_ESTIMATE_PACKAGING_MISSING when no line resolves (field inventoryItems[<itemId>] per line) / "
            + "LOAD_ESTIMATE_TOO_MANY_CARTONS")
    @RequiresPermission(resource = FulfillmentResources.LOAD_ESTIMATES, action = Action.CREATE)
    @Auditable(action = AuditAction.CREATE, resourceType = "load_estimate", resourceId = "#result?.data()?.id()")
    public ApiResponse<LoadEstimateResponse> create(@Valid @RequestBody LoadEstimateRequest request) {
        return ApiResponse.ok(mapper.toResponse(estimates.create(mapper.toCommand(request))));
    }

    @PostMapping("/trial")
    @Operation(summary = "Trial estimate from a box list (EasyCargo sheet, SCRUM-474 TRIAL-FLOW, LP2-9): loads the "
            + "boxes on the chosen vehicle types and answers the viewer's layout with trial=true. NOTHING is stored - "
            + "no estimate row, no audit entry, no event - and the answer cannot be fetched again. Each box weighs its "
            + "line's totalWeightKg over its quantity and the payload is checked; no kits. Any selection mode: "
            + "SINGLE_TYPE, FEWEST_VEHICLES, KEEP_LINES (a line's boxes in one vehicle), PRIORITY_FILL (lines with "
            + "fill=true only top up), OVER_CAPACITY. Same box cap as an estimate. 200; 400 VALIDATION_FAILED, 404 VEHICLE_TYPE_NOT_FOUND, 409 VEHICLE_TYPE_INACTIVE, 422 "
            + "LOAD_ESTIMATE_TOO_MANY_CARTONS")
    @RequiresPermission(resource = FulfillmentResources.LOAD_ESTIMATES, action = Action.CREATE)
    public ApiResponse<TrialLoadEstimateResponse> trial(@Valid @RequestBody TrialLoadEstimateRequest request) {
        return ApiResponse.ok(mapper.toResponse(estimates.trial(mapper.toCommand(request))));
    }

    @GetMapping("/{estimateId}")
    @Operation(summary = "One load estimate, current or superseded; 404 LOAD_ESTIMATE_NOT_FOUND")
    @RequiresPermission(resource = FulfillmentResources.LOAD_ESTIMATES, action = Action.READ)
    public ApiResponse<LoadEstimateResponse> get(@PathVariable UUID estimateId) {
        return ApiResponse.ok(mapper.toResponse(estimates.get(estimateId)));
    }

    @GetMapping
    @Operation(summary = "The current load estimate of a source (sourceType ORDER) at the order's shipping warehouse: "
            + "of the delivery batch deliveryBatchId, or of the whole order when it is absent (the two are not each "
            + "other's); 404 LOAD_ESTIMATE_NOT_FOUND when it has none there (an estimate of the warehouse the order "
            + "shipped from before is not current, see /order-state); 403 OUT_OF_DATA_SCOPE when the order ships from a "
            + "warehouse the caller is not assigned to")
    @RequiresPermission(resource = FulfillmentResources.LOAD_ESTIMATES, action = Action.READ)
    public ApiResponse<LoadEstimateResponse> current(@RequestParam LoadEstimates.SourceType sourceType,
                                                     @RequestParam UUID sourceId,
                                                     @RequestParam(required = false) UUID deliveryBatchId) {
        return ApiResponse.ok(mapper.toResponse(estimates.current(sourceType, sourceId, deliveryBatchId)));
    }

    @GetMapping("/order-state")
    @Operation(summary = "An order's load estimate at its shipping warehouse - of the delivery batch deliveryBatchId, "
            + "or of the whole order when it is absent: current (or absent), and stale - the estimate of another "
            + "warehouse a change of shipping warehouse left behind (code, name, when, by whom; no figures) - when "
            + "there is no current one. 404 NOT_FOUND (unknown order), 409 LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN, 403 "
            + "OUT_OF_DATA_SCOPE when the order ships from a warehouse the caller is not assigned to")
    @RequiresPermission(resource = FulfillmentResources.LOAD_ESTIMATES, action = Action.READ)
    public ApiResponse<LoadEstimateOrderState> orderState(@RequestParam UUID orderId,
                                                          @RequestParam(required = false) UUID deliveryBatchId) {
        return ApiResponse.ok(mapper.toResponse(estimates.orderState(orderId, deliveryBatchId)));
    }
}
