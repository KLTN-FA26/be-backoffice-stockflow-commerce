package com.stockflow.inventory.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.inventory.internal.controller.dto.LotTraceResponse;
import com.stockflow.inventory.internal.domain.LotTrace;
import com.stockflow.inventory.internal.service.LotTraces;
import com.stockflow.inventory.spi.PrintingWorkshops;
import com.stockflow.warehouse.api.WarehouseView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.Optional;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * The lot traceability report (SCRUM-153, WBS 3.6.2.3): the production order, the workshop that
 * printed it and the goods receipt, then every ledger line, then
 * the allocations, picks and customer orders, with the balance left now. Read with {@code inventory-lot-traces:READ}
 * (V20261209000300): kltn-docs 20 §3 gives the report to the warehouse, Sales (customer care) and the Production
 * Coordinator, and the last two do not read the stock ledger itself ({@code inventory-stock-movements:READ}). A
 * warehouse-bound caller sees their own warehouses only.
 */
@RestController
@RequestMapping("/api/v1/inventory/lots")
@Tag(name = "Lot traceability", description = "Batch/lot tracking and the trace report")
class LotTraceController {

    private final LotTraces traces;
    private final ResponseLabels labels;

    LotTraceController(LotTraces traces, ResponseLabels labels) {
        this.traces = traces;
        this.labels = labels;
    }

    @GetMapping
    @Operation(summary = "Lots, changed last first (modifiedOrCreatedAt); by SKU, lot number, warehouse, the days they moved and "
            + "the order they were held or picked for (orderId: a carton of the lot allocated to the order, or a ledger "
            + "line of the order - a pick, a put-back - inside the caller's warehouses)")
    @RequiresPermission(resource = InventoryResources.LOT_TRACES, action = Action.READ, scope = DataScope.WAREHOUSE)
    public ApiResponse<PageResponse<LotTraceResponse.Lot>> lots(
            @RequestParam(required = false) String sku,
            @RequestParam(required = false) String lotNumber,
            @RequestParam(required = false) UUID warehouseId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) UUID orderId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size) {
        PageResponse<LotTrace.Summary> lots = traces.lots(new LotTraces.Query(sku, lotNumber, warehouseId, from, to,
                orderId, page, size == null ? Pages.DEFAULT_PAGE_SIZE : size));
        Map<UUID, WarehouseView> warehouses = labels.warehouses(lots.items().stream()
                .map(LotTrace.Summary::receivingWarehouseId));
        Map<UUID, PrintingWorkshops.Workshop> workshops = labels.workshops(lots.items().stream()
                .map(LotTrace.Summary::productionOrderId));
        return ApiResponse.ok(lots.map(lot -> toResponse(lot, warehouses, workshops)));
    }

    @GetMapping("/{lotId}")
    @Operation(summary = "One lot traced: origin, balances by location, allocations and holds, customer orders")
    @RequiresPermission(resource = InventoryResources.LOT_TRACES, action = Action.READ, scope = DataScope.WAREHOUSE)
    public ApiResponse<LotTraceResponse> trace(@PathVariable UUID lotId,
                                               @RequestParam(required = false) UUID warehouseId,
                                               @AuthenticatedUser Optional<CurrentUser> user) {
        LotTrace trace = traces.trace(lotId, warehouseId, BlindCount.visibilityFor(user));
        return ApiResponse.ok(new LotTraceResponse(toResponse(trace.lot(),
                        labels.warehouses(Stream.of(trace.lot().receivingWarehouseId())),
                        labels.workshops(Stream.ofNullable(trace.lot().productionOrderId()))),
                trace.balances().stream().map(b -> new LotTraceResponse.Balance(b.locationCode(), b.status(),
                        b.onHand(), b.held(), b.hiddenDuringCount())).toList(),
                trace.holds().stream().map(h -> new LotTraceResponse.Hold(h.reservationId(), h.orderId(),
                        h.orderNumber(), h.allocatedFrom(), h.locationCode(), h.quantity(), h.status(),
                        h.reservedAt(), h.closedAt())).toList(),
                trace.orders().stream().map(o -> new LotTraceResponse.OrderLeg(o.orderId(), o.orderNumber(),
                        o.picked(), o.putBack(),
                        o.firstAt(), o.lastAt())).toList()));
    }

    @GetMapping("/{lotId}/movements")
    @Operation(summary = "The lot's stock ledger lines, oldest first")
    @RequiresPermission(resource = InventoryResources.LOT_TRACES, action = Action.READ, scope = DataScope.WAREHOUSE)
    public ApiResponse<PageResponse<LotTraceResponse.Movement>> movements(
            @PathVariable UUID lotId,
            @RequestParam(required = false) UUID warehouseId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @AuthenticatedUser Optional<CurrentUser> user) {
        var lines = traces.movements(lotId, warehouseId, from, to, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size, BlindCount.visibilityFor(user));
        Map<UUID, String> names = labels.names(lines.items().stream().map(LotTrace.Movement::actorId));
        return ApiResponse.ok(lines.map(m -> new LotTraceResponse.Movement(m.movementId(),
                m.type(), m.fromLocation(), m.toLocation(), m.quantity(), m.fromStatus(), m.toStatus(),
                m.referenceType(), m.referenceId(), m.orderId(), m.orderNumber(), m.actorId(), m.occurredAt(),
                m.reason(), ResponseLabels.name(names, m.actorId()))));
    }

    private static LotTraceResponse.Lot toResponse(LotTrace.Summary l, Map<UUID, WarehouseView> warehouses,
                                                   Map<UUID, PrintingWorkshops.Workshop> workshops) {
        PrintingWorkshops.Workshop printed = l.productionOrderId() == null ? null
                : workshops.get(l.productionOrderId());
        return new LotTraceResponse.Lot(l.lotId(), l.sku(), l.lotNumber(), l.receivedAt(), l.origin(),
                l.receivingWarehouseId(), l.receivedQuantity(), l.onHand(),
                l.available(), l.held(), l.productionOrderId(), l.productionOrderCode(),
                ResponseLabels.code(warehouses, l.receivingWarehouseId()),
                ResponseLabels.warehouseName(warehouses, l.receivingWarehouseId()),
                printed == null ? null : printed.id(), printed == null ? null : printed.code(),
                printed == null ? null : printed.name());
    }
}
