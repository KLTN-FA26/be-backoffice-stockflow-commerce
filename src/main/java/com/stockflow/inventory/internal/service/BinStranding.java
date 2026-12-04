package com.stockflow.inventory.internal.service;

import com.stockflow.inventory.internal.domain.BinPacker;
import com.stockflow.inventory.internal.domain.CartonFit;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery.CartonIn;
import com.stockflow.warehouse.api.BinPackingSettings;
import com.stockflow.warehouse.api.BinSize;
import com.stockflow.warehouse.api.StorageLocationView;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.spi.BinOccupants;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * kltn-docs 06 BR-23 (decided 2026-11-05): a change of measures must not strand a carton - leave one standing in a
 * bin it no longer fits, or a bin whose cartons can no longer all stand in it. Two changes can do it, and both ask here:
 *
 * <ul>
 *   <li>the warehouse map resizing a bin or a level's clear height ({@link BinOccupants}, the warehouse's SPI, asked
 *       synchronously by its shelf service so the edit is refused, not undone);</li>
 *   <li>a carton unit's length, width or height changed ({@code UomConversionServiceImpl.change}).</li>
 * </ul>
 *
 * <p>The judgement is the one every move makes ({@link CartonFit}) plus the trial packing putaway judges room by
 * ({@link BinPacker}, owner decision 2026-12-04 - it replaced the bin's volume against the cartons' volumes), with the
 * clearance of the bin's warehouse: the cartons that each fit must still pack together, or the map could approve a size that leaves a bin in the very state
 * putaway refuses. What is not measured is not judged: a carton without a full size, a bin without a clear height has
 * no height limit. Areas are not
 * judged: an area has no capacity (decided 2026-11-13, SCRUM-666) - receiving, dispatch, staging and quarantine are
 * places goods pass through, and a floor's width x length x height is no measure of what fits on it.</p>
 *
 * <p>Not serialised against moves: a carton moved into a bin while the bin is being resized may slip past both
 * checks. The fit trigger ({@code tg_stock_package_fits_bin}) judges the move against the bin as committed.</p>
 */
@Component
class BinStranding implements BinOccupants {

    private final BinOccupancyQuery space;
    private final WarehouseService warehouses;

    BinStranding(BinOccupancyQuery space, WarehouseService warehouses) {
        this.space = space;
        this.warehouses = warehouses;
    }

    @Override
    public List<Stranded> strandedBy(Map<String, BinSize> newSizes) {
        if (newSizes.isEmpty()) {
            return List.of();
        }
        List<CartonIn> cartons = space.cartonsIn(newSizes.keySet());
        List<StorageLocationView> bins = warehouses.findLocations(newSizes.keySet()).stream()
                .filter(location -> location.kind() == StorageLocationView.Kind.BIN).toList();
        Map<String, BinSize> before = bins.stream().filter(location -> location.binSize() != null)
                .collect(Collectors.toMap(StorageLocationView::locationCode, StorageLocationView::binSize));
        return judge(cartons, newSizes::get, cartons, before::get, packers(bins));
    }

    /**
     * Refuses a new size for a carton unit when a carton of it would no longer fit the bin it stands in, or would
     * overfill it.
     *
     * @throws com.stockflow.common.error.BusinessException {@code CARTONS_WOULD_NOT_FIT}, naming the bins and cartons
     */
    void requireUnitResizable(UUID unitId, BigDecimal lengthCm, BigDecimal widthCm, BigDecimal heightCm) {
        List<String> codes = space.locationsOfUnit(unitId);
        if (codes.isEmpty()) {
            return;
        }
        List<StorageLocationView> located = warehouses.findLocations(codes).stream()
                .filter(location -> location.kind() == StorageLocationView.Kind.BIN && location.binSize() != null)
                .toList();
        Map<String, BinSize> bins = located.stream()
                .collect(Collectors.toMap(StorageLocationView::locationCode, StorageLocationView::binSize));
        List<CartonIn> resized = space.cartonsIn(bins.keySet()).stream()
                .map(c -> c.unitId().equals(unitId) ? new CartonIn(c.locationCode(), c.cartonId(), c.unitId(), c.lpn(),
                        new CartonFit.Carton(lengthCm, widthCm, heightCm, c.carton().rotatable())) : c)
                .toList();
        BinOccupants.refuse(judge(resized, bins::get, space.cartonsIn(bins.keySet()), bins::get, packers(located)),
                "the carton unit's new measures");
    }

    /**
     * @param before       the cartons as they stand now, and {@code sizeBefore} the bins' sizes now: a bin whose
     *                     cartons do not pack even before the change (filled under the volume rule, before
     *                     2026-12-04) is not stranded by it, so a change that leaves it no worse - a bin grown, an
     *                     unrelated level's height, a carton unit made smaller - is not refused for it
     */
    private List<Stranded> judge(List<CartonIn> cartons, Function<String, BinSize> sizeOf, List<CartonIn> before,
                                 Function<String, BinSize> sizeBefore, Function<String, BinPacker> packerOf) {
        Map<String, List<CartonIn>> beforeByBin = before.stream()
                .collect(Collectors.groupingBy(CartonIn::locationCode));
        Map<String, List<CartonIn>> byBin = cartons.stream()
                .collect(Collectors.groupingBy(CartonIn::locationCode, LinkedHashMap::new, Collectors.toList()));
        List<Stranded> out = new ArrayList<>();
        byBin.forEach((code, inBin) -> {
            BinSize size = sizeOf.apply(code);
            if (size == null) {
                return;
            }
            CartonFit.Space bin = CartonPlacement.spaceOf(size);
            inBin.stream().filter(c -> !CartonFit.fits(c.carton(), bin))
                    .forEach(c -> out.add(new Stranded(code, c.lpn(), Why.DOES_NOT_FIT)));
            // The cartons that each fit must still stand together. Which one is left out is the packing's choice,
            // not the carton's fault, so the bin is named and no carton (OVER_VOLUME keeps its historical name).
            List<BinPacker.Item> fitting = inBin.stream().filter(c -> CartonFit.fits(c.carton(), bin))
                    .map(c -> new BinPacker.Item(c.lpn(), c.carton())).toList();
            BinPacker packer = packerOf.apply(code);
            if (!packer.fits(bin, fitting)
                    && packs(packer, sizeBefore.apply(code), beforeByBin.getOrDefault(code, List.of()))) {
                out.add(new Stranded(code, null, Why.OVER_VOLUME));
            }
        });
        return out;
    }

    /**
     * The packer of each bin's warehouse, with its clearance (2026-12-04); the default for a code no warehouse knows.
     * Its fill limit plays no part here: the factor is how full the warehouse wants a bin, not whether the goods
     * still stand in it.
     */
    private Function<String, BinPacker> packers(List<StorageLocationView> bins) {
        Map<UUID, BinPacker> byWarehouse = new HashMap<>();
        Map<String, BinPacker> byCode = new HashMap<>();
        for (StorageLocationView bin : bins) {
            if (bin.warehouseId() != null) {
                byCode.put(bin.locationCode(), byWarehouse.computeIfAbsent(bin.warehouseId(),
                        id -> BinSuggestionInputs.ruleOf(warehouses.binPackingSettings(id)
                                .orElse(BinPackingSettings.DEFAULT)).packer()));
            }
        }
        BinPacker fallback = BinSuggestionInputs.ruleOf(BinPackingSettings.DEFAULT).packer();
        return code -> byCode.getOrDefault(code, fallback);
    }

    /** Whether the cartons that fit {@code size} pack together in it; an unknown size packs anything. */
    private static boolean packs(BinPacker packer, BinSize size, List<CartonIn> cartons) {
        if (size == null) {
            return true;
        }
        CartonFit.Space bin = CartonPlacement.spaceOf(size);
        return packer.fits(bin, cartons.stream().filter(c -> CartonFit.fits(c.carton(), bin))
                .map(c -> new BinPacker.Item(c.lpn(), c.carton())).toList());
    }
}
