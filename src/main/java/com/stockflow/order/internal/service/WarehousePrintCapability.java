package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.LinePrintMethods;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.order.internal.domain.Workshop;
import com.stockflow.order.internal.domain.WorkshopRepository;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Whether a warehouse can print an order's lines (owner decision 2026-12-22, points 1-3): one warehouse prints and ships
 * an order, so it must print <b>every</b> line of it, one in stock today included - the stock may run short by another
 * order, and a carton damaged later is printed again there. A warehouse prints a line when one of its ACTIVE workshops
 * does; the lines of one order may be printed by different workshops of it. An order mixing two methods needs a warehouse
 * doing both, else Sales split the pricing request. A line whose design was approved with no method is printed by any
 * workshop - but a warehouse with none in use prints nothing at all.
 *
 * <p>Read when the coordinator chooses the order's warehouse, when a pricing request is confirmed feasible, and when a
 * production order is drawn up and sent - its workshop must then print its lines ({@link #requireWorkshopPrints}), and may
 * have stopped declaring a method since. {@code ordering.warehouse_prints} and {@code workshop_prints} state it in SQL.</p>
 */
@Component
public class WarehousePrintCapability {

    /** A line as this check reads it: its SKU, named in a refusal, and the design it is printed to. */
    public record PrintedLine(String sku, UUID designSnapshotId) {
    }

    /**
     * A line that cannot be printed, and the method its design was approved for; null for a design approved with none,
     * which only a warehouse without a workshop in use cannot print.
     */
    public record Unprintable(String sku, UUID designSnapshotId, String methodCode) {
    }

    /** The lines by SKU with their method codes, and the ids those codes name; a code naming no method any more is absent. */
    private record Checked(List<Unprintable> lines, Map<String, UUID> methodIds) {

        boolean prints(Workshop workshop, Unprintable line) {
            return line.methodCode() == null || methodIds.containsKey(line.methodCode())
                    && workshop.prints(methodIds.get(line.methodCode()));
        }
    }

    private final LinePrintMethods lineMethods;
    private final PrintMethods printMethods;
    private final WorkshopRepository workshops;
    private final WarehouseDirectory warehouses;

    WarehousePrintCapability(LinePrintMethods lineMethods, PrintMethods printMethods,
                             WorkshopRepository workshops, WarehouseDirectory warehouses) {
        this.lineMethods = lineMethods;
        this.printMethods = printMethods;
        this.workshops = workshops;
        this.warehouses = warehouses;
    }

    /**
     * The lines each of {@code warehouseIds} cannot print, by warehouse id (every one present), each by SKU; a fixed
     * number of reads whatever the number of warehouses. A method code that names no method any more is printed nowhere.
     */
    public Map<UUID, List<Unprintable>> unprintable(Collection<UUID> warehouseIds, Collection<PrintedLine> lines) {
        Checked checked = checked(lines);
        Map<UUID, List<Unprintable>> found = new HashMap<>();
        workshops.activeOf(warehouseIds).forEach((warehouse, active) -> found.put(warehouse, checked.lines().stream()
                .filter(line -> active.stream().noneMatch(workshop -> checked.prints(workshop, line))).toList()));
        return found;
    }

    /** The lines {@code warehouseId} cannot print, by SKU; empty when it prints them all. */
    public List<Unprintable> unprintable(UUID warehouseId, Collection<PrintedLine> lines) {
        return unprintable(List.of(warehouseId), lines).get(warehouseId);
    }

    /** The lines each of {@code asked} cannot print, by workshop id (every one present), each by SKU. */
    public Map<UUID, List<Unprintable>> unprintableBy(Collection<Workshop> asked, Collection<PrintedLine> lines) {
        Checked checked = checked(lines);
        Map<UUID, List<Unprintable>> found = new HashMap<>();
        asked.forEach(workshop -> found.put(workshop.id(), checked.lines().stream()
                .filter(line -> !checked.prints(workshop, line)).toList()));
        return found;
    }

    /**
     * @throws BusinessException {@code WAREHOUSE_NOT_FOUND} unless the warehouse is ACTIVE - one closed since it was
     *         chosen prints nothing more; {@code WAREHOUSE_CANNOT_PRINT} naming the first line, by SKU, that no workshop
     *         in use of {@code warehouseId} prints and how many others - or that it has none in use; {@code details.lines}
     *         lists every one with its own method
     */
    public void requirePrints(UUID warehouseId, Collection<PrintedLine> lines) {
        if (warehouses.active().stream().noneMatch(warehouse -> warehouse.id().equals(warehouseId))) {
            throw new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND, "No active warehouse " + warehouseId);
        }
        List<Unprintable> refused = unprintable(warehouseId, lines);
        if (refused.isEmpty()) {
            return;
        }
        String warehouse = warehouses.codeOf(warehouseId).orElseGet(warehouseId::toString);
        if (workshops.activeOf(warehouseId).isEmpty()) {
            throw new BusinessException(ErrorCode.WAREHOUSE_CANNOT_PRINT, "Warehouse " + warehouse + " has no workshop "
                    + "in use", List.of(), Map.of("warehouse", warehouse, "lines", details(refused)),
                    "refusal.order.warehouseNoWorkshop", warehouse);
        }
        Unprintable first = refused.getFirst();
        Set<String> skus = skusOf(refused);
        throw new BusinessException(ErrorCode.WAREHOUSE_CANNOT_PRINT, ("Warehouse %s does not print %s, the method of "
                + "SKU %s (lines it cannot print: %s)").formatted(warehouse, first.methodCode(), first.sku(), skus),
                List.of(), Map.of("warehouse", warehouse, "lines", details(refused)),
                "refusal.order.warehouseCannotPrint", first.sku(), methodName(first), warehouse, skus.size() - 1);
    }

    /** @throws BusinessException {@code WORKSHOP_CANNOT_PRINT}, naming the lines as {@link #requirePrints} does */
    public void requireWorkshopPrints(Workshop workshop, Collection<PrintedLine> lines) {
        List<Unprintable> refused = unprintableBy(List.of(workshop), lines).get(workshop.id());
        if (refused.isEmpty()) {
            return;
        }
        Unprintable first = refused.getFirst();
        Set<String> skus = skusOf(refused);
        throw new BusinessException(ErrorCode.WORKSHOP_CANNOT_PRINT, ("Workshop %s does not print %s, the method of "
                + "SKU %s (lines it cannot print: %s)").formatted(workshop.code(), first.methodCode(), first.sku(), skus),
                List.of(), Map.of("workshop", workshop.code(), "lines", details(refused)),
                "refusal.productionOrder.workshopCannotPrint", first.sku(), methodName(first), workshop.name(),
                skus.size() - 1);
    }

    private Checked checked(Collection<PrintedLine> lines) {
        Map<UUID, String> methodOfSnapshot = lines.isEmpty() ? Map.of() : lineMethods.methodsOf(lines.stream()
                .map(PrintedLine::designSnapshotId).collect(Collectors.toSet()));
        Map<String, UUID> methodIds = new HashMap<>();
        new TreeSet<>(methodOfSnapshot.values()).forEach(code -> printMethods.methodByCode(code)
                .ifPresent(method -> methodIds.put(code, method.id())));
        return new Checked(lines.stream().map(line -> new Unprintable(line.sku(), line.designSnapshotId(),
                methodOfSnapshot.get(line.designSnapshotId())))
                .sorted(Comparator.comparing(Unprintable::sku)).toList(), methodIds);
    }

    private String methodName(Unprintable line) {
        return printMethods.methodByCode(line.methodCode()).map(PrintMethodSummary::name).orElse(line.methodCode());
    }

    private static Set<String> skusOf(List<Unprintable> lines) {
        return lines.stream().map(Unprintable::sku).collect(Collectors.toCollection(TreeSet::new));
    }

    private static List<Map<String, String>> details(List<Unprintable> refused) {
        return refused.stream().map(line -> line.methodCode() == null ? Map.of("sku", line.sku())
                : Map.of("sku", line.sku(), "printMethod", line.methodCode())).toList();
    }
}
