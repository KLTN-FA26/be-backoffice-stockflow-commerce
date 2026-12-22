package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.LinePrintMethods;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.order.internal.domain.WarehousePrintProfile;
import com.stockflow.order.internal.domain.WarehousePrintProfileRepository;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Whether a warehouse can print an order's lines (owner decision 2026-12-22, points 1-3): one warehouse prints and ships
 * an order, so it must print <b>every</b> line of it, one in stock today included - the stock may run short by another
 * order, and a carton damaged later is printed again there. A warehouse prints only the methods it declares; an order
 * mixing two methods needs a warehouse doing both, else Sales split the pricing request. A line whose design was
 * approved with no method is not checked.
 *
 * <p>Read when the coordinator chooses the order's warehouse, when a pricing request is confirmed feasible, and when a
 * production order is drawn up and sent - the warehouse may have stopped declaring a method since.</p>
 */
@Component
public class WarehousePrintCapability {

    /** A line as this check reads it: its SKU, named in a refusal, and the design it is printed to. */
    public record PrintedLine(String sku, UUID designSnapshotId) {
    }

    /** A line the warehouse cannot print, and the method its design was approved for. */
    public record Unprintable(String sku, UUID designSnapshotId, String methodCode) {
    }

    private final LinePrintMethods lineMethods;
    private final PrintMethods printMethods;
    private final WarehousePrintProfileRepository profiles;
    private final WarehouseDirectory warehouses;

    WarehousePrintCapability(LinePrintMethods lineMethods, PrintMethods printMethods,
                             WarehousePrintProfileRepository profiles, WarehouseDirectory warehouses) {
        this.lineMethods = lineMethods;
        this.printMethods = printMethods;
        this.profiles = profiles;
        this.warehouses = warehouses;
    }

    /**
     * The lines each of {@code warehouseIds} cannot print, by warehouse id (every one present), each by SKU; a fixed
     * number of reads whatever the number of warehouses. A method code that names no method any more is printed nowhere.
     */
    public Map<UUID, List<Unprintable>> unprintable(Collection<UUID> warehouseIds, Collection<PrintedLine> lines) {
        Map<UUID, String> methodOfSnapshot = lines.isEmpty() ? Map.of() : lineMethods.methodsOf(lines.stream()
                .map(PrintedLine::designSnapshotId).collect(Collectors.toSet()));
        List<Unprintable> checked = lines.stream()
                .filter(line -> methodOfSnapshot.containsKey(line.designSnapshotId()))
                .map(line -> new Unprintable(line.sku(), line.designSnapshotId(),
                        methodOfSnapshot.get(line.designSnapshotId())))
                .sorted(Comparator.comparing(Unprintable::sku)).toList();
        Map<String, Optional<UUID>> methodIds = new HashMap<>();
        checked.forEach(line -> methodIds.computeIfAbsent(line.methodCode(),
                code -> printMethods.methodByCode(code).map(PrintMethodSummary::id)));
        Map<UUID, WarehousePrintProfile> declared = checked.isEmpty() ? Map.of() : profiles.of(warehouseIds);
        Map<UUID, List<Unprintable>> found = new HashMap<>();
        warehouseIds.forEach(id -> found.put(id, checked.stream()
                .filter(line -> !methodIds.get(line.methodCode()).filter(declared.get(id)::prints).isPresent())
                .toList()));
        return found;
    }

    /** The lines {@code warehouseId} cannot print, by SKU; empty when it prints them all. */
    public List<Unprintable> unprintable(UUID warehouseId, Collection<PrintedLine> lines) {
        return unprintable(List.of(warehouseId), lines).get(warehouseId);
    }

    /**
     * @throws BusinessException {@code WAREHOUSE_NOT_FOUND} unless the warehouse is ACTIVE - one closed since it was
     *         chosen prints nothing more; {@code WAREHOUSE_CANNOT_PRINT} naming the first line, by SKU, that {@code warehouseId}
     *         cannot print and how many others; {@code details.lines} lists every one with its own method
     */
    public void requirePrints(UUID warehouseId, Collection<PrintedLine> lines) {
        if (warehouses.active().stream().noneMatch(warehouse -> warehouse.id().equals(warehouseId))) {
            throw new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND, "No active warehouse " + warehouseId);
        }
        List<Unprintable> refused = unprintable(warehouseId, lines);
        if (refused.isEmpty()) {
            return;
        }
        Unprintable first = refused.get(0);
        String methodName = printMethods.methodByCode(first.methodCode()).map(PrintMethodSummary::name)
                .orElse(first.methodCode());
        String warehouse = warehouses.codeOf(warehouseId).orElseGet(warehouseId::toString);
        Set<String> skus = refused.stream().map(Unprintable::sku).collect(Collectors.toCollection(TreeSet::new));
        throw new BusinessException(ErrorCode.WAREHOUSE_CANNOT_PRINT, ("Warehouse %s does not print %s, the method of "
                + "SKU %s (lines it cannot print: %s)").formatted(warehouse, first.methodCode(), first.sku(), skus),
                List.of(), Map.of("warehouse", warehouse, "lines", refused.stream()
                        .map(line -> Map.of("sku", line.sku(), "printMethod", line.methodCode())).toList()),
                "refusal.order.warehouseCannotPrint", first.sku(), methodName, warehouse, skus.size() - 1);
    }
}
