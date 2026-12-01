package com.stockflow.inventory.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.security.PermissionDeniedException;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.inventory.api.PackagingSpec;
import com.stockflow.inventory.api.PackagingSpecResolver;
import com.stockflow.inventory.internal.controller.dto.InventoryItemResponse;
import com.stockflow.inventory.internal.controller.dto.InventoryItemSummaryResponse;
import com.stockflow.inventory.internal.controller.dto.UpdateItemLogisticsRequest;
import com.stockflow.inventory.internal.service.InventoryItems;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;
import java.util.UUID;

/**
 * Inventory items by their own id. Logistics are edited here, not under a product: the item is what stock hangs off,
 * and a product or variant is only one of the ways to reach it. Reading needs {@code inventory-inventory-items:READ};
 * the PUT needs {@code :UPDATE}, which warehouse staff do not hold.
 *
 * <p>There is no stock policy to edit (team plan 5-5): every SKU is lot-tracked, has no serial numbers and leaves
 * stock first in, first out (kltn-docs 01 BR-17), so {@code PUT /{id}/policy} and the policy filter of the list went
 * with the columns that held a choice nobody may make.</p>
 *
 * <p>The list carries each item's stock (#555) only for a caller who may also read stock
 * ({@code inventory-stock-items:READ}, the guard of {@code /stock-levels}, whose figures these are): reading items
 * must not become a second way to read stock. Without it the stock is null, and asking to filter or sort by stock is
 * 403, since the rows chosen would tell the figures all the same.</p>
 *
 * <p>The resource declares only the actions an endpoint here checks. V20260928006000 also seeded CREATE and EXPORT
 * for it, but an item is opened by placing an order (owner decision Q5, {@code InventoryService.openItems}), never
 * here, and nothing exports them, so the role matrix would offer grants that guard nothing. Undeclared grants are left alone by the matrix rather than shown or removed.</p>
 */
@RestController
@RequestMapping("/api/v1/inventory/items")
@Tag(name = "Inventory items", description = "Logistics of an item, addressed by its own id")
@PermissionResource(
        code = InventoryResources.INVENTORY_ITEMS,
        group = "Inventory",
        label = "Inventory items",
        route = "/inventory/items",
        apiPath = "/api/v1/inventory/items",
        actions = {Action.VIEW_PAGE, Action.READ, Action.UPDATE})
class InventoryItemController {

    private final InventoryItems items;
    private final InventoryItemWebMapper mapper;
    private final PackagingSpecResolver packaging;

    InventoryItemController(InventoryItems items, InventoryItemWebMapper mapper, PackagingSpecResolver packaging) {
        this.items = items;
        this.mapper = mapper;
        this.packaging = packaging;
    }

    @GetMapping
    @Operation(summary = "List inventory items with their stock; sku is exact, q matches SKU or barcode",
            description = "Stock figures are the SKU's levels (GET /inventory/stock-levels) summed over the warehouses "
                    + "shown: the caller's, or only `warehouse`. They are null for a caller without "
                    + "inventory-stock-items:READ, who may then neither filter by stock nor sort but by sku. sort is "
                    + "`property,direction` over sku, onHand, available, lastMovementAt, oldestLotReceivedAt.")
    @RequiresPermission(resource = InventoryResources.INVENTORY_ITEMS, action = Action.READ)
    public ApiResponse<PageResponse<InventoryItemSummaryResponse>> list(
            @RequestParam(required = false) String sku,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String warehouse,
            @RequestParam(required = false) Boolean inStock,
            @RequestParam(required = false) Boolean hasHeld,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + Pages.DEFAULT_PAGE_SIZE) int size,
            @AuthenticatedUser Optional<CurrentUser> user) {
        // Fail closed like BookVisibility: no caller (security off) sees no stock.
        boolean seesStock = user.map(u -> u.can(InventoryResources.STOCK_ITEMS, Action.READ)).orElse(false);
        boolean asksStock = (warehouse != null && !warehouse.isBlank()) || inStock != null || hasHeld != null
                || (sort != null && java.util.Arrays.stream(sort.split(";"))
                        .map(order -> order.split(",")[0].trim())
                        .anyMatch(property -> !property.isEmpty() && !property.equals("sku")));
        if (asksStock && !seesStock) {
            throw new PermissionDeniedException(PermissionCode.of(InventoryResources.STOCK_ITEMS, Action.READ));
        }
        return ApiResponse.ok(items.search(
                new InventoryItems.ItemQuery(sku, q, warehouse, inStock, hasHeld, sort, page, size, seesStock))
                .map(mapper::toSummary));
    }

    @GetMapping("/{id}")
    @Operation(summary = "One inventory item and its logistics")
    @RequiresPermission(resource = InventoryResources.INVENTORY_ITEMS, action = Action.READ)
    public ApiResponse<InventoryItemResponse> get(@PathVariable UUID id) {
        return ApiResponse.ok(mapper.toResponse(items.get(id)));
    }

    @GetMapping("/{id}/packaging-preview")
    @Operation(summary = "How a quantity of this item would be packed for load planning (advisory)",
            description = "quantity is in base units. Returns the carton, the full cartons and the remainder, the "
                    + "rule level used and any warnings; status MISSING (still 200) when the item has no carton unit "
                    + "with a full size and weight. Read-only: nothing is stored.")
    @RequiresPermission(resource = InventoryResources.INVENTORY_ITEMS, action = Action.READ)
    public ApiResponse<PackagingSpec> packagingPreview(@PathVariable UUID id, @RequestParam int quantity) {
        return ApiResponse.ok(packaging.resolve(id, quantity));
    }

    @PutMapping("/{id}/logistics")
    @Operation(summary = "Replace the item's logistics; version is the item's, a stale one is 409")
    @RequiresPermission(resource = InventoryResources.INVENTORY_ITEMS, action = Action.UPDATE)
    public ApiResponse<InventoryItemResponse> describe(@PathVariable UUID id,
                                                       @Valid @RequestBody UpdateItemLogisticsRequest request) {
        return ApiResponse.ok(mapper.toResponse(items.describe(id, request.version(), mapper.toLogistics(request))));
    }
}
