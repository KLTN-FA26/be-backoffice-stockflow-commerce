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
import com.stockflow.order.internal.service.PlatePriceService;
import com.stockflow.order.internal.service.PlatePriceService.ChangeView;
import com.stockflow.order.internal.service.PlatePriceService.ListView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * The plate price list: the price of one plate by print method, for every print product type or for one. Saved by the
 * Sales Manager and the administrator; read by Sales, the Production Coordinator and the Accountant, who see the plates
 * priced from it. Staff only.
 */
@RestController
@Tag(name = "Plate prices", description = "The price of one plate by print method and product type, and its history")
@PermissionResource(
        code = OrderResources.PLATE_PRICES,
        group = "Sales",
        label = "Plate prices",
        route = "/admin/plate-prices",
        apiPath = "/api/v1/plate-prices",
        actions = {Action.VIEW_PAGE, Action.READ, Action.UPDATE})
class PlatePriceController {

    private static final String BASE = "/api/v1/plate-prices";

    private final PlatePriceService prices;

    PlatePriceController(PlatePriceService prices) {
        this.prices = prices;
    }

    /** What the price is for, the price, and the version read: null to create it. The service judges the figure. */
    @Schema(name = "PlatePriceRequest")
    record PriceRequest(@NotBlank(message = "methodCode is required") String methodCode,
                        @Schema(description = "null: the method's price for every print product type") UUID productTypeId,
                        @Schema(description = "Of one plate, whole dong excl. VAT, above 0") BigDecimal unitPrice,
                        @Schema(description = "The version read; null to create the price") Long version,
                        String note) {
    }

    @GetMapping(BASE)
    @Operation(summary = "Every print method with its price of one plate, general and by print product type, and how "
            + "many plate sets wait for a price")
    @RequiresPermission(resource = OrderResources.PLATE_PRICES, action = Action.READ)
    public ApiResponse<ListView> list(@AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(prices.list());
    }

    @PutMapping(BASE)
    @Operation(summary = "Create (no version) or change a price; answers the whole list. Afterwards the sets waiting for "
            + "a price, and those nobody pays yet, take it. 400 PLATE_PRICE_INVALID; 404 PRINT_METHOD_NOT_FOUND, "
            + "PRINT_PRODUCT_TYPE_NOT_FOUND; 409 OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.PLATE_PRICES, action = Action.UPDATE)
    public ApiResponse<ListView> put(@Valid @RequestBody PriceRequest request, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(prices.put(new PlatePriceService.PutCommand(request.methodCode(),
                request.productTypeId(), request.unitPrice(), request.version(), request.note()), user.userId()));
    }

    @DeleteMapping(BASE + "/{id}")
    @Operation(summary = "Remove a price; no plate set changes. Answers the whole list. 404 PLATE_PRICE_NOT_FOUND; 409 "
            + "OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.PLATE_PRICES, action = Action.UPDATE)
    public ApiResponse<ListView> delete(@PathVariable UUID id, @RequestParam long version,
                                        @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(prices.delete(id, version, user.userId()));
    }

    @GetMapping(BASE + "/changes")
    @Operation(summary = "The history of the price list, newest first")
    @RequiresPermission(resource = OrderResources.PLATE_PRICES, action = Action.READ)
    public ApiResponse<PageResponse<ChangeView>> changes(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + Pages.DEFAULT_PAGE_SIZE) int size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(Pages.toResponse(prices.changes(Pages.of(page, size))));
    }
}
