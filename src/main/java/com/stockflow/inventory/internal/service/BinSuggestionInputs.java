package com.stockflow.inventory.internal.service;

import com.stockflow.inventory.internal.domain.BinPacker;
import com.stockflow.inventory.internal.domain.CartonFit;
import com.stockflow.inventory.internal.domain.PutawayRanker.Bin;
import com.stockflow.inventory.internal.domain.PutawayRanker.Need;
import com.stockflow.inventory.internal.domain.PutawayRanker.Occupancy;
import com.stockflow.inventory.internal.domain.PutawayRanker.Walk;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery.BinContents;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery.SkuLot;
import com.stockflow.warehouse.api.PutawayCandidate;
import com.stockflow.warehouse.api.PutawayHold;
import com.stockflow.warehouse.api.PutawayTrips;
import com.stockflow.warehouse.api.StorageLocationView;
import com.stockflow.warehouse.api.WalkingRoutes;
import com.stockflow.warehouse.api.WarehouseService;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * What the bin ranking is fed, gathered once for every caller that asks "which bin takes these cartons": a putaway,
 * a putaway trip planning its cart, and a move of a group of cartons (issue #412). The ranking itself is the pure
 * {@link com.stockflow.inventory.internal.domain.PutawayRanker}; this class only reads the bins, what stands in them
 * and the space held for cartons on their way, so the callers cannot drift apart on what counts as taken.
 *
 * <p>Plain reads with no transaction of their own: they join the caller's.</p>
 */
@Component
class BinSuggestionInputs {

    private final WarehouseService warehouses;
    private final PutawayTrips trips;
    private final BinOccupancyQuery occupancy;
    private final BinPacker packer;
    private final WalkingRoutes walkingRoutes;

    BinSuggestionInputs(WarehouseService warehouses, PutawayTrips trips, BinOccupancyQuery occupancy,
                        BinPacker packer, WalkingRoutes walkingRoutes) {
        this.warehouses = warehouses;
        this.trips = trips;
        this.occupancy = occupancy;
        this.packer = packer;
        this.walkingRoutes = walkingRoutes;
    }

    /** The one trial packer every room check of a bin judges with. */
    BinPacker packer() {
        return packer;
    }

    /**
     * Space that counts as taken although no carton stands there yet (kltn-docs 05 BR-16): a putaway trip holds it
     * for a carton on its cart, or the cart being planned has already given it to an earlier carton.
     */
    record Reserved(String locationCode, String sku, String lotNumber, int units, BigDecimal volumeM3,
                    BigDecimal weightKg, String lpn, CartonFit.Carton carton) {

        /** The place {@code load}'s carton takes in {@code locationCode}, counted in its lot {@code lotNumber}. */
        static Reserved of(String locationCode, BinOccupancyQuery.CartonLoad load, String lotNumber) {
            return new Reserved(locationCode, load.sku(), lotNumber, load.units(), load.volumeM3(), load.weightKg(),
                    load.lpn(), load.carton());
        }
    }

    /**
     * How far a person walks to each of {@code bins} from the nearest of {@code origins} - where the cartons stand
     * (a receiving or quarantine area, the bins a move starts from) - round shelves and walls as the putaway trip's
     * route walks (warehouse :: api {@link WalkingRoutes}). The map is read once; a bin the map cannot place is
     * infinitely far, so it sorts after the placed ones. No origin: {@link Walk#UNKNOWN}, the location code decides.
     */
    Walk walkFrom(UUID warehouseId, Collection<String> origins, List<Bin> bins) {
        List<String> from = origins.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (from.isEmpty() || bins.isEmpty()) {
            return Walk.UNKNOWN;
        }
        Set<String> codes = new HashSet<>(from);
        bins.forEach(bin -> codes.add(bin.locationCode()));
        WalkingRoutes.Distances distances = walkingRoutes.distances(warehouseId, codes);
        return code -> from.stream().mapToDouble(origin -> distances.between(origin, code)).min()
                .orElse(Double.POSITIVE_INFINITY);
    }

    /** The putaway targets of the warehouse, as the ranker reads them. */
    List<Bin> bins(UUID warehouseId) {
        return warehouses.putawayCandidates(warehouseId).stream().map(BinSuggestionInputs::binOf).toList();
    }

    /** One putaway target as the ranker reads it. */
    static Bin binOf(PutawayCandidate candidate) {
        return new Bin(candidate.locationCode(), CartonPlacement.spaceOf(candidate.size()),
                candidate.capacityVolumeM3(), candidate.maxWeightKg());
    }

    /**
     * What the putaway trips on their way hold in the warehouse, except for the carton of {@code exceptTaskId}: a
     * carton does not compete with the space held for itself. A hold in an OVERFLOW area is left out - an area has
     * no volume to run out of (05 BR-13).
     */
    List<Reserved> heldByTrips(UUID warehouseId, UUID exceptTaskId) {
        List<PutawayHold> holds = trips.holds(warehouseId, null).stream()
                .filter(hold -> !hold.putawayTaskId().equals(exceptTaskId) && hold.stockPackageId() != null).toList();
        if (holds.isEmpty()) {
            return List.of();
        }
        Map<UUID, BinOccupancyQuery.CartonLoad> loads = occupancy.loadsOf(holds.stream()
                .map(PutawayHold::stockPackageId).distinct().toList());
        // One lookup for every held location: a warehouse-wide read (the 3D map) must not grow with the bins held.
        Map<UUID, StorageLocationView> locations = new HashMap<>();
        warehouses.findLocationsById(holds.stream().map(PutawayHold::locationId).distinct().toList())
                .forEach(location -> locations.put(location.id(), location));
        List<Reserved> reserved = new ArrayList<>();
        for (PutawayHold hold : holds) {
            BinOccupancyQuery.CartonLoad load = loads.get(hold.stockPackageId());
            StorageLocationView location = locations.get(hold.locationId());
            if (load != null && location != null && location.kind() == StorageLocationView.Kind.BIN) {
                reserved.add(Reserved.of(location.locationCode(), load, load.lotNumber()));
            }
        }
        return reserved;
    }

    /**
     * The occupancy of each bin for this group of cartons: what stands there, the cartons of {@code leaveOut} not
     * counted, plus the space {@code reserved} - a reserved carton counts as standing there, its SKU and lot included
     * when they are the group's. Then reduced for the group ({@link BinContents#toOccupancy}): the same SKU / lot only
     * when the bin holds all of the group. A bin holding nothing and reserved for nothing is absent.
     *
     * <p>Each bin also lists its cartons, standing ones then reserved ones, for the trial packing (owner decision
     * 2026-12-04): one more statement for every bin at once ({@link BinOccupancyQuery#cartonsIn}).</p>
     */
    Map<String, Occupancy> occupancy(Collection<String> locationCodes, Set<SkuLot> group, Collection<UUID> leaveOut,
                                     List<Reserved> reserved) {
        Map<String, BinContents> contents = new HashMap<>(occupancy.contentsOf(locationCodes, group, leaveOut));
        Map<String, List<BinPacker.Item>> items = new HashMap<>();
        Set<UUID> left = new HashSet<>(leaveOut);
        for (BinOccupancyQuery.CartonIn carton : occupancy.cartonsIn(locationCodes)) {
            if (!left.contains(carton.cartonId())) {
                items.computeIfAbsent(carton.locationCode(), code -> new ArrayList<>())
                        .add(new BinPacker.Item(carton.lpn(), carton.carton()));
            }
        }
        for (Reserved r : reserved) {
            if (r.carton() != null) {
                items.computeIfAbsent(r.locationCode(), code -> new ArrayList<>())
                        .add(new BinPacker.Item(r.lpn(), r.carton()));
            }
        }
        Set<String> groupSkus = new HashSet<>();
        group.forEach(pair -> groupSkus.add(pair.sku()));
        for (Reserved r : reserved) {
            BinContents standing = contents.getOrDefault(r.locationCode(), BinContents.EMPTY);
            Set<String> skus = new HashSet<>(standing.skus());
            if (r.sku() != null && groupSkus.contains(r.sku())) {
                skus.add(r.sku());
            }
            Set<SkuLot> lots = new HashSet<>(standing.lots());
            SkuLot pair = new SkuLot(r.sku(), r.lotNumber());
            if (r.lotNumber() != null && group.contains(pair)) {
                lots.add(pair);
            }
            contents.put(r.locationCode(), new BinContents(standing.units() + r.units(),
                    standing.volumeM3().add(r.volumeM3() == null ? BigDecimal.ZERO : r.volumeM3()),
                    standing.weightKg().add(r.weightKg() == null ? BigDecimal.ZERO : r.weightKg()), skus, lots));
        }
        Map<String, Occupancy> out = new HashMap<>();
        contents.forEach((code, c) -> out.put(code,
                c.withCartons(items.getOrDefault(code, List.of())).toOccupancy(group)));
        return out;
    }

    /** The usable OVERFLOW areas of a warehouse, by location code. */
    List<String> overflowAreas(UUID warehouseId) {
        return CartonPlacement.overflowAreas(warehouses, warehouseId);
    }

    /** What each of these cartons takes of a bin; see {@link BinOccupancyQuery#needsOf}. */
    Map<UUID, Need> needsOf(Collection<UUID> cartonIds) {
        return occupancy.needsOf(cartonIds);
    }

    /** What each of these cartons adds to a bin; see {@link BinOccupancyQuery#loadsOf}. */
    Map<UUID, BinOccupancyQuery.CartonLoad> loadsOf(Collection<UUID> cartonIds) {
        return occupancy.loadsOf(cartonIds);
    }
}
