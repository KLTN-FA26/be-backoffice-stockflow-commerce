package com.stockflow.inventory.internal.controller;

import com.stockflow.inventory.api.CartonSpec;
import com.stockflow.inventory.api.InventoryControlService;
import com.stockflow.inventory.api.InventoryService;
import com.stockflow.inventory.api.StockAvailability;
import com.stockflow.inventory.internal.service.StockConsumption;
import com.stockflow.inventory.internal.controller.dto.ReservationRowResponse;
import com.stockflow.inventory.internal.controller.dto.WarehouseStockItemResponse;
import com.stockflow.inventory.internal.domain.ReservationStatus;
import com.stockflow.inventory.internal.domain.StockStatus;
import com.stockflow.inventory.internal.service.StockBrowsing;
import com.stockflow.inventory.internal.controller.dto.StockItemResponse;
import com.stockflow.inventory.internal.controller.dto.StockLevelResponse;
import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.WarehouseScope;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * HTTP entry point for inventory.
 *
 * <p><b>Thin by rule.</b> It converts a request into a command, calls the service, converts the
 * result into a response. No transaction, no business rule, no repository — {@code ArchitectureTest}
 * rejects a controller that imports anything from {@code internal.domain} or
 * {@code internal.repository}.</p>
 *
 * <p><b>The {@code @PermissionResource} block is a catalog row, not documentation.</b> It declares
 * which screen this endpoint group backs, its frontend route, and which of the seven actions it
 * supports. {@code PermissionCatalogScanner} reads these at startup to build the permission matrix
 * the admin screen renders, so the matrix is generated from the code that actually serves the
 * request rather than maintained by hand in a seed script that drifts.</p>
 *
 * <p><b>Handler methods are public.</b> {@code @RequiresPermission} and {@code @Auditable} are
 * applied by Spring AOP proxies, which advise a package-private method only when the generated
 * proxy happens to land in the same package and classloader. When that does not hold the advice is
 * skipped silently - and a skipped {@code @RequiresPermission} is an endpoint with no authorisation
 * at all. Public is the only form where the guard is guaranteed to run.</p>
 */
@RestController
@RequestMapping("/api/v1/inventory")
@Tag(name = "Inventory", description = "Stock on hand, availability and reservations")
@PermissionResource(
        code = InventoryResources.STOCK_ITEMS,
        group = "Inventory",
        label = "Stock on hand",
        route = "/inventory/stock",
        apiPath = "/api/v1/inventory/stock-items",
        // UPDATE guards moving stock and asking for a correction (StockOperationsController).
        actions = {Action.VIEW_PAGE, Action.READ, Action.UPDATE, Action.EXPORT})
class InventoryController {

    private final InventoryService inventoryService;
    private final InventoryControlService inventoryControl;
    private final StockConsumption stockConsumption;
    private final StockBrowsing browsing;
    private final InventoryWebMapper mapper;

    InventoryController(InventoryService inventoryService, InventoryControlService inventoryControl,
                        StockConsumption stockConsumption, StockBrowsing browsing, InventoryWebMapper mapper) {
        this.inventoryService = inventoryService;
        this.inventoryControl = inventoryControl;
        this.stockConsumption = stockConsumption;
        this.browsing = browsing;
        this.mapper = mapper;
    }

    /** Pieces in one carton of the SKU, for showing stock in cartons too (kltn-docs 01 BR-09); null: no carton unit. */
    private Integer unitsPerCarton(Sku sku) {
        return inventoryControl.cartonSpec(sku).map(CartonSpec::unitsPerCarton).orElse(null);
    }

    @GetMapping("/stock-items")
    @Operation(summary = "Stock for one SKU, broken down by location, oldest receipt first")
    @RequiresPermission(resource = InventoryResources.STOCK_ITEMS,
            action = Action.READ, scope = DataScope.WAREHOUSE)
    public ApiResponse<List<StockItemResponse>> stockItems(@RequestParam("sku") String sku,
                                                           @AuthenticatedUser Optional<CurrentUser> user) {
        List<StockAvailability> rows = inventoryService.availabilityOf(new Sku(sku));
        Integer perCarton = unitsPerCarton(new Sku(sku));
        // SCRUM-146: the books of a slot under a count are not for a counter; the row stays, its quantities do not.
        Set<UUID> held = BlindCount.visibilityFor(user).hidesCountedSlots()
                ? browsing.underCount(rows.stream().map(StockAvailability::stockPackageId).toList())
                : Set.of();
        return ApiResponse.ok(rows.stream().map(row -> held.contains(row.stockPackageId())
                ? mapper.toResponse(row, perCarton).hidden() : mapper.toResponse(row, perCarton)).toList());
    }

    @GetMapping("/warehouses/{warehouseId}/stock-items")
    @Operation(summary = "Every stock row of one warehouse, in any status, page by page (SCRUM-462)",
            description = "location narrows to a location code prefix inside the warehouse (HCM-A01); rows with"
                    + " nothing on hand are left out unless includeEmpty=true. Sort: locationCode (default), sku,"
                    + " lotNumber, onHand, receivedAt.")
    @RequiresPermission(resource = InventoryResources.STOCK_ITEMS,
            action = Action.READ, scope = DataScope.WAREHOUSE)
    public ApiResponse<PageResponse<WarehouseStockItemResponse>> warehouseStock(
            @PathVariable UUID warehouseId,
            @RequestParam(required = false) String location,
            @RequestParam(required = false) String sku,
            @RequestParam(name = "lot", required = false) String lotNumber,
            @RequestParam(name = "status", required = false) List<StockStatus> statuses,
            @RequestParam(defaultValue = "false") boolean includeEmpty,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @RequestParam(required = false) String sort,
            @AuthenticatedUser Optional<CurrentUser> user) {
        return ApiResponse.ok(browsing.warehouseStock(warehouseId, new StockBrowsing.StockQuery(location, sku,
                lotNumber, statuses, includeEmpty, page, size == null ? Pages.DEFAULT_PAGE_SIZE : size, sort),
                BlindCount.visibilityFor(user))
                .map(mapper::toResponse));
    }

    @GetMapping("/stock-levels")
    @Operation(summary = "Inventory Level of one SKU per warehouse: on hand, available, reserved, ATP")
    @RequiresPermission(resource = InventoryResources.STOCK_ITEMS, action = Action.READ)
    public ApiResponse<List<StockLevelResponse>> stockLevels(@RequestParam("sku") String sku) {
        return ApiResponse.ok(mapper.toLevelResponses(inventoryService.levelsOf(new Sku(sku)),
                unitsPerCarton(new Sku(sku))));
    }

    @GetMapping("/stock-items/atp")
    @Operation(summary = "Available to promise for one SKU, system-wide or for one warehouse")
    @RequiresPermission(resource = InventoryResources.STOCK_ITEMS, action = Action.READ)
    public ApiResponse<Integer> availableToPromise(@RequestParam("sku") String sku,
                                                   @RequestParam(value = "warehouse", required = false) String warehouse) {
        if (warehouse != null && !warehouse.isBlank()) {
            // BR-SEC-002: a warehouse not assigned to a limited caller is refused, not answered with a silent 0.
            WarehouseScope.requirePrefix(WarehouseScope.prefixOf(warehouse));
            return ApiResponse.ok(inventoryService.availableToPromise(new Sku(sku), warehouse));
        }
        return ApiResponse.ok(WarehouseScope.restriction()
                .map(allowed -> availableAt(new Sku(sku), allowed.prefixes()))
                .orElseGet(() -> inventoryService.availableToPromise(new Sku(sku))));
    }

    /**
     * The "system-wide" figure for a caller limited to warehouses: what their own warehouses can promise, never more
     * than the system can (each warehouse's figure is capped at the system-wide one, so their sum may not be). Checked
     * here and not in {@code InventoryService.availableToPromise(Sku)}, which other modules call for the whole system.
     */
    private int availableAt(Sku sku, Set<String> prefixes) {
        int own = inventoryService.availableToPromiseByWarehouse(sku).entrySet().stream()
                .filter(entry -> prefixes.contains(entry.getKey()))
                .mapToInt(Map.Entry::getValue)
                .sum();
        return own == 0 ? 0 : Math.min(own, inventoryService.availableToPromise(sku));
    }

    @GetMapping("/reservations")
    @Operation(summary = "Holds, changed last first (closed_at, else reserved_at): by order, SKU, status or warehouse (SCRUM-462)")
    @RequiresPermission(resource = InventoryResources.RESERVATIONS,
            action = Action.READ, scope = DataScope.WAREHOUSE)
    public ApiResponse<PageResponse<ReservationRowResponse>> reservations(
            @RequestParam(required = false) UUID orderId,
            @RequestParam(required = false) String sku,
            @RequestParam(name = "status", required = false) List<ReservationStatus> statuses,
            @RequestParam(required = false) String warehouse,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size) {
        return ApiResponse.ok(browsing.reservations(new StockBrowsing.ReservationQuery(orderId, sku, statuses,
                warehouse, page, size == null ? Pages.DEFAULT_PAGE_SIZE : size)).map(mapper::toResponse));
    }

    @GetMapping("/reservations/{reservationId}")
    @Operation(summary = "One hold")
    @RequiresPermission(resource = InventoryResources.RESERVATIONS,
            action = Action.READ, scope = DataScope.WAREHOUSE)
    public ApiResponse<ReservationRowResponse> reservation(@PathVariable UUID reservationId) {
        return ApiResponse.ok(mapper.toResponse(browsing.reservation(reservationId)));
    }

    /**
     * Close a hold by hand: the goods have left the shelf, so deduct them for real.
     *
     * <p><b>For operations, not for picking.</b> A pick line deducts its hold in-process, in its own
     * transaction, through {@code inventory :: consumption} (SCRUM-275): {@code fulfillment} never
     * calls this endpoint. It stays for an operator who has to consume a hold outside a pick task, and
     * runs the same implementation — the hold becomes CONSUMED, its carton leaves stock, one {@code PICK}
     * ledger row names the order and {@code StockDeducted} is published. A hold that is no longer HELD
     * is a 409 {@code RESERVATION_NOT_ACTIVE}. Guarded by {@code UPDATE} rather than {@code CREATE}: it
     * changes an existing hold, it does not make one.</p>
     *
     * <p>A sub-resource ({@code /consumption}) rather than {@code PATCH /reservations/{id}} with a
     * status field, so the permission model can distinguish "may confirm a pick" from "may edit a
     * reservation" — those are different people in a warehouse.</p>
     */
    @PostMapping("/reservations/{reservationId}/consumption")
    @Operation(summary = "Deduct the stock a reservation was holding, outside a pick task")
    @RequiresPermission(resource = InventoryResources.RESERVATIONS,
            action = Action.UPDATE, scope = DataScope.WAREHOUSE)
    public ApiResponse<Void> consume(@PathVariable UUID reservationId,
                                     @AuthenticatedUser CurrentUser actor) {
        stockConsumption.consume(reservationId, actor.userId());
        return ApiResponse.ok(null);
    }

    @DeleteMapping("/reservations/{reservationId}")
    @Operation(summary = "Release a hold")
    @RequiresPermission(resource = InventoryResources.RESERVATIONS,
            action = Action.DELETE, scope = DataScope.WAREHOUSE)
    public ApiResponse<Void> release(@PathVariable UUID reservationId,
                              @RequestParam(value = "reason", required = false) String reason) {
        inventoryService.release(reservationId, reason);
        return ApiResponse.ok(null);
    }
}
