package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.ratelimit.RateLimit;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.common.validation.ValidSku;
import com.stockflow.order.internal.service.QuoteWarehouseAvailability;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * The hint beside a quote's "Kho dự kiến xuất" (owner decision 2026-12-06): for the quote's lines, or a draft's not saved
 * yet, each active warehouse's cartons available to promise against the cartons asked for, and whether its projected
 * free room takes what it lacks - the figures of the order's own shipping-warehouse options, since the order ships from
 * the quote's warehouse unless Sales change it. Nothing is held or stored.
 *
 * <p>Guarded by {@code quotes:UPDATE}, what Sales draw a quote up with; the {@code quotes} resource is declared by
 * {@link QuoteController} ({@code PermissionCatalog} refuses a code declared twice), so this controller declares none.
 * Staff only. The capacity board's m³ figures are sent only to a caller who may read the board
 * ({@code warehouse-capacity:READ}), as the order's options send them; the warnings always are. A warehouse manager
 * limited to some warehouses is shown those only, as there.</p>
 *
 * <p>Handler methods are public: the permission aspect needs a proxied public method.</p>
 */
@RestController
@Tag(name = "Quotes", description = "B2B quotes: what each warehouse could do for the quote's lines")
class QuoteWarehouseAvailabilityController {

    private static final String SUMMARY = "Per active warehouse, best first (the order of an order's shipping-warehouse "
            + "options): warehouseId, warehouseCode, warehouseName, holdsEveryLine, availableCartons (of the lines, "
            + "capped at what each asks), lines [{lineId, sku, cartons (asked), availableCartons (to promise there, "
            + "whole cartons of the line's count)}], projectedFreeM3, pendingM3, freeIfAllApprovedM3, neededM3 (what would "
            + "be produced there: the cartons lacking times a carton), exceedsProjected (true: the projected free room "
            + "does not take neededM3 - a warning), exceedsIfAllApproved. The m³ figures are null for a caller without "
            + "warehouse-capacity:READ. Nothing is held: a hint, not a promise";

    /** A line of a draft: cartons of a SKU, in its carton unit of now. */
    @Schema(name = "QuoteWarehouseAvailabilityLine", description = "Cartons of a SKU on the quote being drawn up")
    record LineRequest(
            @Schema(example = "LY12OZ-0312345678-01") @NotBlank(message = "sku is required") @ValidSku String sku,
            @Min(value = 1, message = "cartons must be at least 1")
            @Max(value = 3000, message = "cartons must be at most 3000") int cartons) {
    }

    @Schema(name = "QuoteWarehouseAvailabilityRequest")
    record LinesRequest(
            @NotEmpty(message = "at least one line") @Size(max = 50, message = "at most 50 lines")
            List<@Valid @NotNull LineRequest> lines) {
    }

    private final QuoteWarehouseAvailability availability;

    QuoteWarehouseAvailabilityController(QuoteWarehouseAvailability availability) {
        this.availability = availability;
    }

    @GetMapping("/api/v1/quotes/{quoteId}/warehouse-availability")
    @Operation(summary = "What each warehouse could do for the quote's lines (owner decision 2026-12-06): the cartons "
            + "accepted once accepted, else proposed. originWarehouse {warehouseId, warehouseCode, warehouseName}: the "
            + "warehouse the quote names now, null when none. " + SUMMARY + ". Staff only; 404 NOT_FOUND")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.UPDATE)
    public ApiResponse<QuoteWarehouseAvailability.Availability> ofQuote(@PathVariable UUID quoteId,
                                                                        @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(shown(availability.ofQuote(quoteId), user));
    }

    @PostMapping("/api/v1/quotes/warehouse-availability")
    @Operation(summary = "The same for a draft's lines not saved yet (owner decision 2026-12-06): each SKU in its "
            + "carton unit of now, as saving the draft writes it; quoteId and originWarehouse null, lineId null. "
            + SUMMARY + ". Staff only; 400 VALIDATION_FAILED, 409 CARTON_SPEC_MISSING for a SKU without a single "
            + "carton unit, 429 past 120 calls a minute")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.UPDATE)
    @RateLimit(limit = 120, perSeconds = 60, key = RateLimit.Key.USER, bucket = "quote-warehouse-availability")
    public ApiResponse<QuoteWarehouseAvailability.Availability> ofLines(@Valid @RequestBody LinesRequest request,
                                                                        @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(shown(availability.ofLines(request.lines().stream()
                .map(line -> new QuoteWarehouseAvailability.Line(line.sku(), line.cartons())).toList()), user));
    }

    /** What the caller is sent: their warehouses only, and the board's figures only if they may read the board. */
    private static QuoteWarehouseAvailability.Availability shown(QuoteWarehouseAvailability.Availability found,
                                                                 CurrentUser user) {
        java.util.Set<UUID> limit = com.stockflow.order.internal.service.OrderWarehouseVisibility.limitOf(user);
        QuoteWarehouseAvailability.Availability visible = limit == null ? found
                : new QuoteWarehouseAvailability.Availability(found.quoteId(), found.originWarehouse(),
                        found.warehouses().stream().filter(option -> limit.contains(option.warehouseId())).toList());
        return user.can(OrderResources.WAREHOUSE_CAPACITY, Action.READ) ? visible : visible.withoutRoom();
    }
}
