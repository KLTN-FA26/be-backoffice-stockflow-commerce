package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.domain.GeoPoint;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.controller.dto.FreightDistancePolicyRequests;
import com.stockflow.order.internal.controller.dto.FreightDistancePolicyResponses;
import com.stockflow.order.internal.domain.FreightDistancePolicy;
import com.stockflow.order.internal.domain.FreightDistancePricing;
import com.stockflow.order.internal.service.FreightDistancePolicyService;
import com.stockflow.order.internal.service.FreightDistanceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The shipping fee policy by distance band x m3 (pricing plan 2026-12-03 section 2; owner decisions Q1, Q3), under the
 * permission the plan names: {@code sales-freight-budget-settings}, declared by {@link FreightSettingsResourceDeclaration} -
 * the Sales Manager (and the System Admin) change the policy and the warehouses' departure points, Sales read them and
 * price batches with them. Staff only.
 */
@RestController
@Tag(name = "Freight settings", description = "The shipping fee policy by distance band x m3")
class FreightDistancePolicyController {

    private static final String POLICY = "/api/v1/freight-settings/distance-policy";
    private static final String ORIGINS = "/api/v1/freight-settings/origins";

    private final FreightDistancePolicyService policies;
    private final FreightDistanceService distances;

    FreightDistancePolicyController(FreightDistancePolicyService policies, FreightDistanceService distances) {
        this.policies = policies;
        this.distances = distances;
    }

    @GetMapping(POLICY)
    @Operation(summary = "The policy in force: bands, minimum fee per batch, rounding step, who saved it and why")
    @RequiresPermission(resource = OrderResources.FREIGHT_BUDGET_SETTINGS, action = Action.READ)
    public ApiResponse<FreightDistancePolicyResponses.Policy> policy(@AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(response(policies.current()));
    }

    @PutMapping(POLICY)
    @Operation(summary = "Save a new version (plan 2.3). The version number read and a reason are required; bands are "
            + "given by where they end, the last with none. A save whose figures equal those in force writes nothing. "
            + "Quotes priced before keep the version they used. 400 VALIDATION_FAILED, 409 OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.FREIGHT_BUDGET_SETTINGS, action = Action.UPDATE)
    public ApiResponse<FreightDistancePolicyResponses.Policy> savePolicy(
            @Valid @RequestBody FreightDistancePolicyRequests.Save request, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        List<FreightDistancePolicy.BandSpec> bands = request.bands().stream().map(b -> new FreightDistancePolicy
                .BandSpec(b.code(), b.toKm(), b.dropFee(), b.pricePerM3(), b.pricePerExtraKm())).toList();
        return ApiResponse.ok(response(policies.save(request.versionNo(), bands, request.minimumFee(),
                request.roundingStep(), request.note(), user.userId())));
    }

    @GetMapping(POLICY + "/versions")
    @Operation(summary = "Every version, newest first: the change log (who, when, why, every figure)")
    @RequiresPermission(resource = OrderResources.FREIGHT_BUDGET_SETTINGS, action = Action.READ)
    public ApiResponse<PageResponse<FreightDistancePolicyResponses.Policy>> versions(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + Pages.DEFAULT_PAGE_SIZE) int size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(Pages.toResponse(policies.versions(page, size), FreightDistancePolicyController::response));
    }

    @PostMapping(POLICY + "/estimate")
    @Operation(summary = "Price delivery batches under the policy in force (plan 2.1): per batch the m3, the band and "
            + "the fee, and their total, excl. VAT. The distance is Goong's road distance from the warehouse's "
            + "departure point to the delivery point, or a band chosen by hand; with neither, no estimate and the "
            + "reason (NO_ORIGIN, NO_DESTINATION, UNAVAILABLE). Writes nothing but the distance it was answered")
    @RequiresPermission(resource = OrderResources.FREIGHT_BUDGET_SETTINGS, action = Action.READ)
    public ApiResponse<FreightDistancePolicyResponses.Estimate> estimate(
            @Valid @RequestBody FreightDistancePolicyRequests.Estimate request, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        GeoPoint destination;
        try {
            destination = GeoPoint.ofNullable(request.latitude(), request.longitude(), request.geoSource());
        } catch (IllegalArgumentException outside) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, outside.getMessage());
        }
        List<FreightDistancePolicyService.BatchQuery> batches = new ArrayList<>();
        for (FreightDistancePolicyRequests.Batch batch : request.batches()) {
            batches.add(new FreightDistancePolicyService.BatchQuery(batch.volumeM3(), batch.cartons()));
        }
        FreightDistancePolicyService.EstimateView view = policies.estimate(new FreightDistancePolicyService
                .EstimateQuery(request.warehouseId(), destination, request.bandCode(), batches));
        return ApiResponse.ok(response(view));
    }

    @GetMapping(ORIGINS)
    @Operation(summary = "Every warehouse in use and the point its trucks leave from (null while none is set)")
    @RequiresPermission(resource = OrderResources.FREIGHT_BUDGET_SETTINGS, action = Action.READ)
    public ApiResponse<List<FreightDistancePolicyResponses.Origin>> origins(@AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(distances.origins().stream().map(FreightDistancePolicyController::response).toList());
    }

    @GetMapping(ORIGINS + "/changes")
    @Operation(summary = "The log of departure points set, newest first (pricing round 2 item 9): at most 200. A point "
            + "is set once, so an entry has no point before, except those from before the lock")
    @RequiresPermission(resource = OrderResources.FREIGHT_BUDGET_SETTINGS, action = Action.READ)
    public ApiResponse<List<FreightDistancePolicyResponses.OriginChange>> originChanges(
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(distances.originChanges(200).stream().map(c ->
                new FreightDistancePolicyResponses.OriginChange(c.warehouseId(), c.addressBefore(), c.latitudeBefore(),
                        c.longitudeBefore(), c.addressAfter(), c.latitudeAfter(), c.longitudeAfter(), c.changedBy(),
                        c.changedByName(), c.changedAt())).toList());
    }

    @PutMapping(ORIGINS + "/{warehouseId}")
    @Operation(summary = "Set, once, where a warehouse's trucks leave from: a Goong suggestion (GOONG) or the map pin "
            + "dragged (PIN) (plan 2.2; set once, owner decision 2026-12-04). Send version null. 404 "
            + "WAREHOUSE_NOT_FOUND, 400 VALIDATION_FAILED, 409 FREIGHT_ORIGIN_LOCKED when the warehouse has a point "
            + "already (it is never changed), 409 OPTIMISTIC_LOCK when a version was sent for a point no longer there")
    @RequiresPermission(resource = OrderResources.FREIGHT_BUDGET_SETTINGS, action = Action.UPDATE)
    public ApiResponse<FreightDistancePolicyResponses.Origin> setOrigin(
            @PathVariable UUID warehouseId, @Valid @RequestBody FreightDistancePolicyRequests.Origin request,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(response(distances.setOrigin(warehouseId, request.version(), request.address(),
                request.latitude(), request.longitude(), request.geoSource(), user.userId())));
    }

    private static FreightDistancePolicyResponses.Policy response(FreightDistancePolicyService.PolicyView view) {
        List<FreightDistancePolicy.Band> bands = view.policy().bands();
        List<FreightDistancePolicyResponses.Band> shown = new ArrayList<>();
        for (int i = 0; i < bands.size(); i++) {
            FreightDistancePolicy.Band b = bands.get(i);
            shown.add(new FreightDistancePolicyResponses.Band(i + 1, b.code(), b.fromKm(), b.toKm(), b.dropFee(),
                    b.pricePerM3(), b.pricePerExtraKm()));
        }
        return new FreightDistancePolicyResponses.Policy(view.id(), view.versionNo(), shown,
                view.policy().minimumFee(), view.policy().roundingStep(), view.note(), view.savedAt(),
                view.savedByName());
    }

    private static FreightDistancePolicyResponses.Estimate response(FreightDistancePolicyService.EstimateView view) {
        FreightDistancePricing.Estimate estimate = view.estimate();
        String status = view.distance() == null ? null : view.distance().status().name();
        if (estimate == null) {
            return new FreightDistancePolicyResponses.Estimate(view.policyId(), status, null, null, null, false, null,
                    null, List.of(), null);
        }
        return new FreightDistancePolicyResponses.Estimate(view.policyId(), status, estimate.km(),
                estimate.policyVersionNo(), estimate.bandCode(), estimate.bandChosenByHand(), estimate.minimumFee(),
                estimate.roundingStep(), estimate.batches().stream().map(b -> new FreightDistancePolicyResponses
                        .BatchFee(b.batchNo(), b.volumeM3(), b.dropFee(), b.volumeFee(), b.extraKmFee(),
                        b.subtotal(), b.minimumApplied(), b.fee())).toList(), estimate.total());
    }

    private static FreightDistancePolicyResponses.Origin response(FreightDistanceService.OriginView view) {
        GeoPoint point = view.point();
        return new FreightDistancePolicyResponses.Origin(view.warehouseId(), view.warehouseCode(),
                view.warehouseName(), view.address(), GeoPoint.latitudeOf(point), GeoPoint.longitudeOf(point),
                GeoPoint.sourceOf(point), view.version(), view.updatedAt(), view.updatedByName());
    }
}
