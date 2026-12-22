package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.LinePrintMethods;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestLine;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Which ACTIVE warehouses can print a pricing request (owner decision 2026-12-22): one warehouse prints and ships a whole
 * order, so the request is feasible only when one of them prints <b>every</b> line. A fact of the moment, read by the
 * coordinator's feasibility confirmation and listed in the costing facts so the Accountant can estimate freight; nothing
 * is chosen or recorded - the order's warehouse is chosen once the order is confirmed.
 *
 * <p>The rule is {@link WarehousePrintCapability}'s; {@code tg_pricing_request_producible} states the same in SQL.</p>
 */
@Component
class PrintingWarehouses {

    /**
     * @param byLine      the warehouses printing each line (by line id, in line order), by code
     * @param unprintable the lines that keep the request from being printed at one place: those no warehouse prints,
     *                    else - each is printed somewhere, but nowhere all of them - every line with a method; empty when
     *                    one warehouse prints them all
     */
    record Capable(Map<UUID, List<WarehouseDirectory.Warehouse>> byLine, List<PricingRequest.Unprintable> unprintable) {
    }

    private final WarehouseDirectory warehouses;
    private final WarehousePrintCapability capability;
    private final LinePrintMethods lineMethods;

    PrintingWarehouses(WarehouseDirectory warehouses, WarehousePrintCapability capability,
                       LinePrintMethods lineMethods) {
        this.warehouses = warehouses;
        this.capability = capability;
        this.lineMethods = lineMethods;
    }

    Capable of(PricingRequest request) {
        List<WarehouseDirectory.Warehouse> active = warehouses.active();
        Map<UUID, List<WarehousePrintCapability.Unprintable>> cannot = capability.unprintable(
                active.stream().map(WarehouseDirectory.Warehouse::id).toList(), request.lines().stream()
                        .map(l -> new WarehousePrintCapability.PrintedLine(l.sku(), l.designSnapshotId())).toList());
        Map<UUID, List<WarehouseDirectory.Warehouse>> byLine = new LinkedHashMap<>();
        for (PricingRequestLine line : request.lines()) {
            byLine.put(line.id(), active.stream().filter(w -> cannot.get(w.id()).stream()
                    .noneMatch(u -> u.designSnapshotId().equals(line.designSnapshotId()))).toList());
        }
        if (active.stream().anyMatch(w -> cannot.get(w.id()).isEmpty())) {
            return new Capable(byLine, List.of());
        }
        Map<UUID, String> methods = lineMethods.methodsOf(request.lines().stream()
                .map(PricingRequestLine::designSnapshotId).distinct().toList());
        // A line with no method is one of them only while no warehouse has a workshop in use at all.
        List<PricingRequestLine> nowhere = request.lines().stream().filter(l -> byLine.get(l.id()).isEmpty()).toList();
        List<PricingRequestLine> withMethod = request.lines().stream()
                .filter(l -> methods.containsKey(l.designSnapshotId())).toList();
        return new Capable(byLine, (nowhere.isEmpty() ? withMethod : nowhere).stream()
                .map(l -> new PricingRequest.Unprintable(l.id(), methods.get(l.designSnapshotId()))).toList());
    }
}
