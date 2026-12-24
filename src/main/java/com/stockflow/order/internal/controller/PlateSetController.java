package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.domain.PlateRetiredKind;
import com.stockflow.order.internal.domain.PlateSetCause;
import com.stockflow.order.internal.service.PlateSetService;
import com.stockflow.order.internal.service.PlateSetService.PlateSetView;
import com.stockflow.order.internal.service.PlateSetService.SettingView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * The screen "Khuôn" (THIET-KE k.8; KE-HOACH 3.11): the plate sets of customers' SKUs, kept by the Production
 * Coordinator, read by the Sales Manager and the Accountant. The resource is declared by
 * {@code PlateSetsResourceDeclaration}, seeded before this controller (V20270420000400). Staff only.
 */
@RestController
@Tag(name = "Plate sets", description = "Plate sets of customers' SKUs: keepers, costs, extension, remake, retirement")
class PlateSetController {

    private static final String BASE = "/api/v1/plate-sets";

    private final PlateSetService plateSets;

    PlateSetController(PlateSetService plateSets) {
        this.plateSets = plateSets;
    }

    /** "Vẫn dùng được": a later day, more units, or both, with why. */
    @Schema(name = "PlateSetExtensionRequest")
    record ExtensionRequest(@NotNull(message = "version is required") Long version,
                            LocalDate until,
                            @Min(value = 1, message = "units is at least 1") Long units,
                            @NotBlank(message = "note is required")
                            @Size(max = 500, message = "note is at most 500 characters") String note) {
    }

    /** "Làm lại khuôn". */
    @Schema(name = "PlateSetRemakeRequest")
    record RemakeRequest(@NotNull(message = "version is required") Long version,
                         @NotNull(message = "cause is required")
                         @Schema(description = "REMAKE_EXPIRED, REMAKE_WORN or REMAKE_WORKSHOP") PlateSetCause cause,
                         @Schema(description = "REMAKE_EXPIRED only: the company bears it, for the quote or order "
                                 + "named (agreed before the plates expired)") boolean companyBorne,
                         @Schema(description = "With companyBorne: the quote (SENT or ACCEPTED, sent by the keep-until "
                                 + "day) it is borne for; else null") UUID borneForQuoteId,
                         @Schema(description = "With companyBorne, instead of a quote: the order (not yet in "
                                 + "production, agreed by the keep-until day) it is borne for; else null")
                         UUID borneForOrderId,
                         @Size(max = 500, message = "note is at most 500 characters") String note) {
    }

    /** "Làm đủ bộ": a full set of its own for a revision whose PARTIAL set's base is retired (owner decision D3). */
    @Schema(name = "PlateSetFullSetRequest")
    record FullSetRequest(@NotNull(message = "version is required") Long version,
                          @NotNull(message = "cause is required")
                          @Schema(description = "REMAKE_WORN (the customer pays) or REMAKE_WORKSHOP (the company bears "
                                  + "it), as the base's retirement allows: base.fullSetCauses of the PARTIAL set")
                          PlateSetCause cause,
                          @Size(max = 500, message = "note is at most 500 characters") String note) {
    }

    /** "Đánh dấu hỏng / mòn / khác". */
    @Schema(name = "PlateSetRetirementRequest")
    record RetirementRequest(@NotNull(message = "version is required") Long version,
                             @NotNull(message = "kind is required")
                             @Schema(description = "WORN, DAMAGED_OR_LOST_BY_WORKSHOP or OTHER") PlateRetiredKind kind,
                             @NotBlank(message = "reason is required")
                             @Size(max = 500, message = "reason is at most 500 characters") String reason) {
    }

    /** "Chuyển khuôn sang". */
    @Schema(name = "PlateSetTransferRequest")
    record TransferRequest(@NotNull(message = "version is required") Long version,
                           @NotNull(message = "workshopId is required") UUID workshopId,
                           @Size(max = 500, message = "note is at most 500 characters") String note) {
    }

    /** The cost corrected, with why. */
    @Schema(name = "PlateSetCostRequest")
    record CostRequest(@NotNull(message = "version is required") Long version,
                       @NotNull(message = "cost is required") BigDecimal cost,
                       @NotBlank(message = "reason is required")
                       @Size(max = 500, message = "reason is at most 500 characters") String reason) {
    }

    @Schema(name = "PlateSettingRequest")
    record SettingRequest(@NotNull(message = "version is required") Long version,
                          @NotNull(message = "expiryNoticeDays is required") Integer expiryNoticeDays) {
    }

    @GetMapping(BASE)
    @Operation(summary = "Plate sets, the row changed last first; filter by the workshop keeping it, "
            + "status (NOT_MADE, IN_USE, EXPIRED, "
            + "RETIRED - EXPIRED worked out now from the method's limits), expiring within N days, SKU (part of it) "
            + "and customer")
    @RequiresPermission(resource = OrderResources.PLATE_SETS, action = Action.READ)
    public ApiResponse<PageResponse<PlateSetView>> list(@RequestParam(required = false) UUID holderWorkshopId,
                                                        @RequestParam(required = false) String status,
                                                        @RequestParam(required = false) Integer expiringWithinDays,
                                                        @RequestParam(required = false) String sku,
                                                        @RequestParam(required = false) UUID customerId,
                                                        @RequestParam(defaultValue = "0") int page,
                                                        @RequestParam(required = false) Integer size,
                                                        @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        int pageSize = Math.max(1, Math.min(size == null ? Pages.DEFAULT_PAGE_SIZE : size, 100));
        return ApiResponse.ok(plateSets.list(new PlateSetService.Filter(holderWorkshopId, status,
                expiringWithinDays, sku == null || sku.isBlank() ? null : sku, customerId), Math.max(0, page),
                pageSize));
    }

    @GetMapping(BASE + "/{id}")
    @Operation(summary = "One plate set with its history and the production orders that printed with it. 404 "
            + "PLATE_SET_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.PLATE_SETS, action = Action.READ)
    public ApiResponse<PlateSetView> one(@PathVariable UUID id, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(plateSets.get(id));
    }

    @PostMapping(BASE + "/{id}/extension")
    @Operation(summary = "The set still prints: keep it to a later day and/or for more units, with why. 409 "
            + "PLATE_SET_STATE_INVALID unless it is kept and in use, OPTIMISTIC_LOCK; 400 PLATE_SET_INVALID")
    @RequiresPermission(resource = OrderResources.PLATE_SETS, action = Action.UPDATE)
    public ApiResponse<PlateSetView> extend(@PathVariable UUID id, @Valid @RequestBody ExtensionRequest request,
                                            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(plateSets.extend(id, request.version(), request.until(), request.units(),
                request.note(), user.userId()));
    }

    @PostMapping(BASE + "/{id}/remake")
    @Operation(summary = "New plates for an expired, worn or workshop-damaged set, at the plate price list's price (no cost "
            + "when it has none): answers the new set (NOT_MADE). An "
            + "expired set is retired REPLACED. Every live PARTIAL set built on the old set takes the new one as its "
            + "base. 409 PLATE_SET_STATE_INVALID, OPTIMISTIC_LOCK; 400 PLATE_SET_INVALID")
    @RequiresPermission(resource = OrderResources.PLATE_SETS, action = Action.UPDATE)
    public ApiResponse<PlateSetView> remake(@PathVariable UUID id, @Valid @RequestBody RemakeRequest request,
                                            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(plateSets.remake(id, request.version(), request.cause(),
                request.companyBorne(), request.borneForQuoteId(), request.borneForOrderId(), request.note(),
                user.userId()));
    }

    @PostMapping(BASE + "/{id}/full-set")
    @Operation(summary = "A full set of plates for the revision SKU of a PARTIAL set whose base is retired and not made "
            + "again, at the plate price list's price: answers the new set (NOT_MADE); the PARTIAL set is retired REPLACED and production orders not yet "
            + "in production print with the new set. Who pays follows why the base was retired. 409 "
            + "PLATE_SET_STATE_INVALID (details.reason), OPTIMISTIC_LOCK; 400 PLATE_SET_INVALID")
    @RequiresPermission(resource = OrderResources.PLATE_SETS, action = Action.UPDATE)
    public ApiResponse<PlateSetView> fullSet(@PathVariable UUID id, @Valid @RequestBody FullSetRequest request,
                                             @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(plateSets.fullSet(id, request.version(), request.cause(),
                request.note(), user.userId()));
    }

    @PostMapping(BASE + "/{id}/retirement")
    @Operation(summary = "Retire the set for good, with why. 409 PLATE_SET_STATE_INVALID, OPTIMISTIC_LOCK; 400 "
            + "PLATE_SET_INVALID")
    @RequiresPermission(resource = OrderResources.PLATE_SETS, action = Action.UPDATE)
    public ApiResponse<PlateSetView> retire(@PathVariable UUID id, @Valid @RequestBody RetirementRequest request,
                                            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(plateSets.retire(id, request.version(), request.kind(), request.reason(),
                user.userId()));
    }

    @PostMapping(BASE + "/{id}/transfer")
    @Operation(summary = "Another workshop in use, of any warehouse, keeps the set. 404 WORKSHOP_NOT_FOUND; 409 "
            + "WORKSHOP_INACTIVE, PLATE_SET_STATE_INVALID, OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.PLATE_SETS, action = Action.UPDATE)
    public ApiResponse<PlateSetView> transfer(@PathVariable UUID id, @Valid @RequestBody TransferRequest request,
                                              @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(plateSets.transfer(id, request.version(), request.workshopId(), request.note(),
                user.userId()));
    }

    @PutMapping(BASE + "/{id}/cost")
    @Operation(summary = "Correct the cost by hand, with why: while NOT_MADE, for a set made for every run, or the "
            + "first cost of a set that has none. The set no longer follows the plate price list. Sales Manager. 409 "
            + "PLATE_SET_STATE_INVALID, OPTIMISTIC_LOCK; 400 PLATE_SET_INVALID")
    @RequiresPermission(resource = OrderResources.PLATE_PRICES, action = Action.UPDATE)
    public ApiResponse<PlateSetView> correctCost(@PathVariable UUID id, @Valid @RequestBody CostRequest request,
                                                 @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(plateSets.correctCost(id, request.version(), request.cost(), request.reason(),
                user.userId()));
    }

    @GetMapping("/api/v1/plate-settings")
    @Operation(summary = "How many days ahead a set about to expire is announced")
    @RequiresPermission(resource = OrderResources.PLATE_SETS, action = Action.READ)
    public ApiResponse<SettingView> setting(@AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(plateSets.setting());
    }

    @PutMapping("/api/v1/plate-settings")
    @Operation(summary = "Change how many days ahead (1-365) a set about to expire is announced. 400 PLATE_SET_INVALID; "
            + "409 OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.PLATE_SETS, action = Action.UPDATE)
    public ApiResponse<SettingView> updateSetting(@Valid @RequestBody SettingRequest request,
                                                  @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(plateSets.updateSetting(request.version(), request.expiryNoticeDays()));
    }
}
