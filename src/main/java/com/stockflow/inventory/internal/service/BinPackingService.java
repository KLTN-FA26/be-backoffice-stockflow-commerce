package com.stockflow.inventory.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.inventory.api.BlindCountQueries;
import com.stockflow.inventory.internal.domain.BinPacker;
import com.stockflow.inventory.internal.domain.CartonFit;
import com.stockflow.inventory.internal.domain.PutawayRanker;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery.CartonLoad;
import com.stockflow.inventory.internal.service.BinSuggestionInputs.Reserved;
import com.stockflow.warehouse.api.BinCapacity;
import com.stockflow.warehouse.api.StorageLocationView;
import com.stockflow.warehouse.api.WarehouseCapacities;
import com.stockflow.warehouse.api.WarehouseService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The trial packing of one bin, to be drawn (owner decision 2026-12-04): the arrangement {@link BinPacker} finds for
 * what stands in the bin, what putaway trips hold a place for, and - for a putaway task - the task's carton. Read only:
 * nothing is stored, positions are one arrangement that exists, not where the cartons stand.
 *
 * <p>For a task the inputs are the ones the suggestions are ranked with (the task's carton left out of what stands,
 * every other trip's holds, the carton named {@link PutawayRanker#INCOMING_REF} as the ranker names it), and
 * {@code refusal} is {@link PutawayRanker#refusal} on them: the picture and the suggestion are one judgement.</p>
 *
 * <p>The warehouse 3D map (owner request 2026-12-05) reads every bin of a warehouse, or of one shelf, at once
 * ({@link #ofWarehouse}, {@link #ofShelf}): the same per-bin assembly as {@link #ofBin}, over reads made once for all
 * the bins, so the number of statements does not grow with the bins. Those two also respect a blind count (kltn-docs
 * 20 BR-07): a bin holding a carton the caller may not see the books of is returned empty, {@code countHidden} - a
 * bin with only its counted cartons left out would still tell the count by difference. {@link #ofBin} does the same,
 * so the bin the map opens does not tell what the warehouse read hid.</p>
 */
@Service
public class BinPackingService {

    /** What a drawn carton is in the bin. */
    public enum Kind { STANDING, RESERVED, INCOMING }

    public record PlacedCarton(String lpn, String sku, Kind kind, int xMm, int yMm, int zMm, int widthMm,
                               int lengthMm, int heightMm, boolean turned) {
    }

    public record LeftCarton(String lpn, String sku, Kind kind, BinPacker.LeftReason reason) {
    }

    /**
     * @param heightM     the bin's clear height; null on a legacy level, which limits no height
     * @param fillPercent the placed cartons' volume of the bin's; null without a clear height
     * @param refusal     for a task: why the bin does not take its carton (size, room or weight), null when it does;
     *                    always null for a bin read alone
     * @param countHidden a carton in the bin is under a blind count the caller may not see the books of: nothing is
     *                    placed or left and there is no fill; never for a putaway task's bin ({@link #ofTask})
     */
    public record BinPackingView(String locationCode, BigDecimal widthM, BigDecimal lengthM, BigDecimal heightM,
                                 boolean drawable, boolean fits, BigDecimal fillPercent,
                                 PutawayRanker.Refusal refusal, List<PlacedCarton> placed, List<LeftCarton> left,
                                 boolean countHidden) {
    }

    private final WarehouseService warehouses;
    private final WarehouseCapacities capacities;
    private final BinOccupancyQuery occupancy;
    private final BinSuggestionInputs inputs;
    private final PutawayService putaway;
    private final BlindCountQueries blindCounts;

    BinPackingService(WarehouseService warehouses, WarehouseCapacities capacities, BinOccupancyQuery occupancy,
                      BinSuggestionInputs inputs, PutawayService putaway, BlindCountQueries blindCounts) {
        this.warehouses = warehouses;
        this.capacities = capacities;
        this.occupancy = occupancy;
        this.inputs = inputs;
        this.putaway = putaway;
        this.blindCounts = blindCounts;
    }

    /**
     * A bin as it stands, with the places trips hold in it. 404 for an unknown code or one that is not a bin. A bin
     * holding a carton under a blind count the caller may not see the books of is read empty, {@code countHidden}, as
     * {@link #ofWarehouse} reads it (kltn-docs 20 BR-07): the 3D map opens a bin by this read too.
     */
    @Transactional(readOnly = true)
    public BinPackingView ofBin(String locationCode) {
        StorageLocationView bin = warehouses.findLocation(locationCode)
                .filter(location -> location.kind() == StorageLocationView.Kind.BIN)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOCATION_NOT_FOUND, "No bin " + locationCode));
        WarehouseScope.requireLocation(bin.locationCode());
        List<UUID> ids = occupancy.cartonsIn(List.of(bin.locationCode())).stream()
                .map(BinOccupancyQuery.CartonIn::cartonId)
                .toList();
        if (!ids.isEmpty() && !blindCounts.hiddenFromCaller(ids).isEmpty()) {
            return hiddenView(bin);
        }
        List<Drawn> cartons = new ArrayList<>(standingOf(ids, occupancy.loadsOf(ids)));
        cartons.addAll(reserved(bin, null));
        return view(bin, cartons, null);
    }

    /**
     * Every bin of a warehouse on the layout that holds a carton or a place a trip holds, by location code. An
     * unknown warehouse has none. 403 for a warehouse outside the caller's scope.
     */
    @Transactional(readOnly = true)
    public List<BinPackingView> ofWarehouse(UUID warehouseId) {
        WarehouseScope.requireWarehouse(warehouseId);
        return ofBins(warehouseId, binCodes(warehouseId, null), false);
    }

    /**
     * Every bin of one shelf of a warehouse, empty ones too (the shelf view lists them all), by location code.
     * {@code shelfCode} is the shelf's own code ({@code A01}), in either case; an unknown shelf has no bins.
     */
    @Transactional(readOnly = true)
    public List<BinPackingView> ofShelf(UUID warehouseId, String shelfCode) {
        WarehouseScope.requireWarehouse(warehouseId);
        String shelf = shelfCode == null ? "" : shelfCode.trim().toUpperCase(Locale.ROOT);
        return ofBins(warehouseId, binCodes(warehouseId, shelf), true);
    }

    private List<String> binCodes(UUID warehouseId, String shelfCode) {
        return capacities.binsOf(warehouseId).stream()
                .filter(bin -> shelfCode == null || shelfCode.equalsIgnoreCase(bin.shelfCode()))
                .map(BinCapacity::locationCode)
                .toList();
    }

    /** One read per kind of fact for all the bins, then each bin packed as {@link #ofBin} packs it. */
    private List<BinPackingView> ofBins(UUID warehouseId, List<String> codes, boolean keepEmpty) {
        if (codes.isEmpty()) {
            return List.of();
        }
        List<StorageLocationView> bins = warehouses.findLocations(codes).stream()
                .filter(location -> location.kind() == StorageLocationView.Kind.BIN)
                // Taken off the layout: the map has no place to draw it.
                .filter(location -> location.status() != StorageLocationView.Status.INACTIVE)
                .sorted(Comparator.comparing(StorageLocationView::locationCode))
                .toList();
        Map<String, List<UUID>> standingByBin = occupancy.cartonsIn(codes).stream()
                .collect(Collectors.groupingBy(BinOccupancyQuery.CartonIn::locationCode, LinkedHashMap::new,
                        Collectors.mapping(BinOccupancyQuery.CartonIn::cartonId, Collectors.toList())));
        List<UUID> ids = standingByBin.values().stream().flatMap(List::stream).toList();
        Map<UUID, CartonLoad> loads = ids.isEmpty() ? Map.of() : occupancy.loadsOf(ids);
        Map<String, List<Reserved>> heldByBin = inputs.heldByTrips(warehouseId, null).stream()
                .filter(r -> r.carton() != null)
                .collect(Collectors.groupingBy(Reserved::locationCode));
        Set<UUID> hidden = ids.isEmpty() ? Set.of() : blindCounts.hiddenFromCaller(ids);
        Set<String> counted = new HashSet<>();
        standingByBin.forEach((code, inBin) -> {
            if (inBin.stream().anyMatch(hidden::contains)) {
                counted.add(code);
            }
        });

        List<BinPackingView> views = new ArrayList<>();
        for (StorageLocationView bin : bins) {
            String code = bin.locationCode();
            if (counted.contains(code)) {
                views.add(hiddenView(bin));
                continue;
            }
            List<Drawn> cartons = new ArrayList<>(standingOf(standingByBin.getOrDefault(code, List.of()), loads));
            cartons.addAll(reservedOf(heldByBin.getOrDefault(code, List.of())));
            if (keepEmpty || !cartons.isEmpty()) {
                views.add(view(bin, cartons, null));
            }
        }
        return views;
    }

    /** A bin under a blind count, as a caller who may not see the books reads it: its size and nothing in it. */
    private static BinPackingView hiddenView(StorageLocationView bin) {
        var size = bin.binSize();
        boolean drawable = size != null && size.width() != null && size.length() != null;
        return new BinPackingView(bin.locationCode(), size == null ? null : size.width(),
                size == null ? null : size.length(), size == null ? null : size.usableHeight(), drawable, true, null,
                null, List.of(), List.of(), true);
    }

    /**
     * A bin with a putaway task's carton added, judged as the task's suggestions are. Any bin of the task's
     * warehouse, suggested or not.
     */
    @Transactional(readOnly = true)
    public BinPackingView ofTask(UUID taskId, String locationCode) {
        PutawayService.ForPacking task = putaway.forPacking(taskId, locationCode);
        StorageLocationView bin = task.bin();
        List<Drawn> cartons = new ArrayList<>(standing(bin.locationCode(), task.stockPackageId()));
        List<Reserved> held = reservedOf(bin, task.taskId());
        held.forEach(r -> cartons.add(new Drawn(r.lpn(), r.lpn(), r.sku(), Kind.RESERVED, r.carton())));
        String incoming = PutawayRanker.INCOMING_REF + 0;
        cartons.add(new Drawn(incoming, task.lpn(), task.sku(), Kind.INCOMING, task.need().carton()));

        PutawayRanker.Refusal refusal = refusalOf(task, held);
        return view(bin, cartons, refusal);
    }

    /** The ranker's own verdict on the same reads the suggestions use. */
    private PutawayRanker.Refusal refusalOf(PutawayService.ForPacking task, List<Reserved> held) {
        StorageLocationView bin = task.bin();
        // A bin that is not a putaway target (not flagged, not usable) is judged by size and room all the same; its
        // load limit is known only for a target.
        PutawayRanker.Bin judged = warehouses.putawayCandidate(task.warehouseId(), bin.locationCode())
                .map(BinSuggestionInputs::binOf)
                .orElseGet(() -> new PutawayRanker.Bin(bin.locationCode(), CartonPlacement.spaceOf(bin.binSize()),
                        bin.binSize() == null ? null : bin.binSize().volumeM3(), null));
        PutawayRanker.Occupancy occupied = inputs.occupancy(List.of(bin.locationCode()),
                        Set.of(new BinOccupancyQuery.SkuLot(task.sku(), task.lotNumber())),
                        List.of(task.stockPackageId()), held)
                .getOrDefault(bin.locationCode(), PutawayRanker.Occupancy.EMPTY);
        return PutawayRanker.refusal(inputs.packer(), task.need(), judged, occupied);
    }

    private List<Drawn> standing(String locationCode, UUID leaveOut) {
        List<UUID> ids = occupancy.cartonsIn(List.of(locationCode)).stream()
                .map(BinOccupancyQuery.CartonIn::cartonId)
                .filter(id -> !id.equals(leaveOut))
                .toList();
        return standingOf(ids, occupancy.loadsOf(ids));
    }

    /** The cartons standing in a bin, in the order read: the packer is deterministic on its input order. */
    private static List<Drawn> standingOf(List<UUID> ids, Map<UUID, CartonLoad> loads) {
        List<Drawn> out = new ArrayList<>();
        for (UUID id : ids) {
            CartonLoad load = loads.get(id);
            if (load != null) {
                out.add(new Drawn(load.lpn(), load.lpn(), load.sku(), Kind.STANDING, load.carton()));
            }
        }
        return out;
    }

    private List<Drawn> reserved(StorageLocationView bin, UUID exceptTaskId) {
        return reservedOf(reservedOf(bin, exceptTaskId));
    }

    private static List<Drawn> reservedOf(List<Reserved> held) {
        return held.stream().map(r -> new Drawn(r.lpn(), r.lpn(), r.sku(), Kind.RESERVED, r.carton())).toList();
    }

    private List<Reserved> reservedOf(StorageLocationView bin, UUID exceptTaskId) {
        return inputs.heldByTrips(bin.warehouseId(), exceptTaskId).stream()
                .filter(r -> r.locationCode().equals(bin.locationCode()) && r.carton() != null)
                .toList();
    }

    private BinPackingView view(StorageLocationView bin, List<Drawn> cartons, PutawayRanker.Refusal refusal) {
        var size = bin.binSize();
        Map<String, Drawn> byRef = new HashMap<>();
        cartons.forEach(c -> byRef.put(c.ref(), c));
        BinPacker.Packing packing = inputs.packer().pack(CartonPlacement.spaceOf(size),
                cartons.stream().map(c -> new BinPacker.Item(c.ref(), c.carton())).toList());

        List<PlacedCarton> placed = packing.placed().stream().map(p -> {
            Drawn d = byRef.get(p.ref());
            return new PlacedCarton(d.lpn(), d.sku(), d.kind(), p.xMm(), p.yMm(), p.zMm(), p.widthMm(), p.lengthMm(),
                    p.heightMm(), p.turned());
        }).toList();
        List<LeftCarton> left = new ArrayList<>();
        if (packing.drawable()) {
            packing.left().forEach(l -> {
                Drawn d = byRef.get(l.ref());
                left.add(new LeftCarton(d.lpn(), d.sku(), d.kind(), l.reason()));
            });
        }
        return new BinPackingView(bin.locationCode(), size == null ? null : size.width(),
                size == null ? null : size.length(), size == null ? null : size.usableHeight(), packing.drawable(),
                packing.fits(), fillPercent(size == null ? null : size.volumeM3(), placed), refusal, placed,
                List.copyOf(left), false);
    }

    private static BigDecimal fillPercent(BigDecimal binVolumeM3, List<PlacedCarton> placed) {
        if (binVolumeM3 == null || binVolumeM3.signum() == 0) {
            return null;
        }
        long mm3 = placed.stream().mapToLong(p -> (long) p.widthMm() * p.lengthMm() * p.heightMm()).sum();
        return BigDecimal.valueOf(mm3).movePointLeft(9).multiply(BigDecimal.valueOf(100))
                .divide(binVolumeM3, 1, RoundingMode.HALF_UP);
    }

    /** A carton to draw: {@code ref} the name the packer knows it by, {@code lpn} the one people read. */
    private record Drawn(String ref, String lpn, String sku, Kind kind,
                         CartonFit.Carton carton) {
    }
}
