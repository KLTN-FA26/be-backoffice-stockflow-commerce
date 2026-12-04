package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.controller.dto.PricingSettingRequests;
import com.stockflow.order.internal.controller.dto.PricingSettingResponses.PlateFeeChangeResponse;
import com.stockflow.order.internal.controller.dto.PricingSettingResponses.PlateFeeLookupResponse;
import com.stockflow.order.internal.controller.dto.PricingSettingResponses.PlateFeeResponse;
import com.stockflow.order.internal.controller.dto.PricingSettingResponses.ThresholdChangeResponse;
import com.stockflow.order.internal.controller.dto.PricingSettingResponses.ThresholdResponse;
import com.stockflow.order.internal.service.PlateFeeDefaultService;
import com.stockflow.order.internal.service.PriceApprovalSettingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * The pricing settings (pricing plan 2026-12-03 sections 1 and 3, owner decision Q6): the price-approval threshold that
 * used to sit in the configuration file, and the default plate fees, each with its change log. The Sales Manager (and the
 * System Admin) change them, Sales read them - who keeps a parameter is not who uses it, and the grants say so. Staff
 * only.
 */
@RestController
@Tag(name = "Pricing settings", description = "The price-approval threshold and the default plate fees")
@PermissionResource(code = OrderResources.PRICING_SETTINGS, group = "Sales", label = "Pricing settings",
        route = "/admin/pricing-settings", apiPath = "/api/v1/pricing-settings",
        actions = {Action.READ, Action.UPDATE})
class PricingSettingController {

    private static final String THRESHOLD = "/api/v1/pricing-settings/price-approval";
    private static final String PLATE_FEES = "/api/v1/pricing-settings/plate-fees";

    private final PriceApprovalSettingService threshold;
    private final PlateFeeDefaultService plateFees;

    PricingSettingController(PriceApprovalSettingService threshold, PlateFeeDefaultService plateFees) {
        this.threshold = threshold;
        this.plateFees = plateFees;
    }

    @GetMapping(THRESHOLD)
    @Operation(summary = "The price-approval threshold in force (14 BR-10), its version and who changed it last")
    @RequiresPermission(resource = OrderResources.PRICING_SETTINGS, action = Action.READ)
    public ApiResponse<ThresholdResponse> priceApproval(@AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(response(threshold.view()));
    }

    @PutMapping(THRESHOLD)
    @Operation(summary = "Change it (Q6). The version read is required; a change is logged with who, when, from, to and "
            + "the note; a save that changes nothing writes nothing. Applies to the next price check; a review already "
            + "decided keeps its threshold. 400 VALIDATION_FAILED (outside [0, 100), more than 2 decimals), 409 "
            + "OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.PRICING_SETTINGS, action = Action.UPDATE)
    public ApiResponse<ThresholdResponse> updatePriceApproval(
            @Valid @RequestBody PricingSettingRequests.ThresholdUpdate request, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(response(threshold.update(request.version(), request.thresholdPercent(), request.note(),
                user.userId())));
    }

    @GetMapping(THRESHOLD + "/changes")
    @Operation(summary = "The threshold's change log, newest first")
    @RequiresPermission(resource = OrderResources.PRICING_SETTINGS, action = Action.READ)
    public ApiResponse<PageResponse<ThresholdChangeResponse>> priceApprovalChanges(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + Pages.DEFAULT_PAGE_SIZE) int size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(Pages.toResponse(threshold.changes(page, size), c -> new ThresholdChangeResponse(c.id(),
                c.changedAt(), c.changedById(), c.changedByName(), c.thresholdBefore(), c.thresholdAfter(),
                c.note())));
    }

    @GetMapping(PLATE_FEES)
    @Operation(summary = "The default plate fees (plan section 3), the rows for every product first")
    @RequiresPermission(resource = OrderResources.PRICING_SETTINGS, action = Action.READ)
    public ApiResponse<List<PlateFeeResponse>> plateFees(@AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(plateFees.list().stream().map(PricingSettingController::response).toList());
    }

    @PostMapping(PLATE_FEES)
    @Operation(summary = "Add a default plate fee for a product (or every product) and a number of colours (or any); "
            + "logged. 400 VALIDATION_FAILED, 404 PRODUCT_NOT_FOUND, 409 PLATE_FEE_DEFAULT_DUPLICATE")
    @RequiresPermission(resource = OrderResources.PRICING_SETTINGS, action = Action.UPDATE)
    public ApiResponse<PlateFeeResponse> createPlateFee(@Valid @RequestBody PricingSettingRequests.PlateFeeCreate request,
                                                        @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(response(plateFees.create(request.productId(), request.colourCount(), request.amount(),
                request.taxRatePercent(), request.note(), user.userId())));
    }

    @PutMapping(PLATE_FEES + "/{id}")
    @Operation(summary = "Change a default's amount or VAT rate; logged when either moves. 404 "
            + "PLATE_FEE_DEFAULT_NOT_FOUND, 409 OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.PRICING_SETTINGS, action = Action.UPDATE)
    public ApiResponse<PlateFeeResponse> updatePlateFee(@PathVariable UUID id,
                                                        @Valid @RequestBody PricingSettingRequests.PlateFeeUpdate request,
                                                        @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(response(plateFees.update(id, request.version(), request.amount(),
                request.taxRatePercent(), request.note(), user.userId())));
    }

    @DeleteMapping(PLATE_FEES + "/{id}")
    @Operation(summary = "Remove a default; the log keeps it. A change of the table, so UPDATE. 404 "
            + "PLATE_FEE_DEFAULT_NOT_FOUND, 409 OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.PRICING_SETTINGS, action = Action.UPDATE)
    public ApiResponse<Void> deletePlateFee(@PathVariable UUID id, @RequestParam long version,
                                            @RequestParam(required = false) String note,
                                            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        plateFees.delete(id, version, note, user.userId());
        return ApiResponse.ok(null);
    }

    @GetMapping(PLATE_FEES + "/changes")
    @Operation(summary = "The default plate fees' change log, newest first")
    @RequiresPermission(resource = OrderResources.PRICING_SETTINGS, action = Action.READ)
    public ApiResponse<PageResponse<PlateFeeChangeResponse>> plateFeeChanges(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + Pages.DEFAULT_PAGE_SIZE) int size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(Pages.toResponse(plateFees.changes(page, size), c -> new PlateFeeChangeResponse(c.id(),
                c.plateFeeDefaultId(), c.action(), c.productId(), c.colourCount(), c.amountBefore(), c.amountAfter(),
                c.taxRateBefore(), c.taxRateAfter(), c.changedAt(), c.changedById(), c.changedByName(), c.note())));
    }

    @GetMapping(PLATE_FEES + "/lookup")
    @Operation(summary = "What a plate-fee line for this SKU (printed in this many colours, if known) starts from: the "
            + "most specific default, and the VAT rate it takes")
    @RequiresPermission(resource = OrderResources.PRICING_SETTINGS, action = Action.READ)
    public ApiResponse<PlateFeeLookupResponse> lookupPlateFee(@RequestParam String sku,
                                                              @RequestParam(required = false) Integer colours,
                                                              @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        PlateFeeDefaultService.Lookup found = plateFees.lookup(sku, colours);
        return ApiResponse.ok(new PlateFeeLookupResponse(found.sku(), found.productId(), found.colourCount(),
                found.defaultId(), found.amount(), found.taxRatePercent(), found.taxRateFromDefault()));
    }

    private static ThresholdResponse response(PriceApprovalSettingService.View view) {
        return new ThresholdResponse(view.thresholdPercent(), view.version(), view.updatedAt(), view.updatedByName());
    }

    private static PlateFeeResponse response(PlateFeeDefaultService.View view) {
        return new PlateFeeResponse(view.id(), view.productId(), view.productCode(), view.productName(),
                view.colourCount(), view.amount(), view.taxRatePercent(), view.version(), view.updatedAt(),
                view.updatedByName());
    }
}
