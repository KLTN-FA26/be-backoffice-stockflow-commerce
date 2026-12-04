package com.stockflow.inventory.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.inventory.internal.domain.BinPacker;
import com.stockflow.inventory.internal.domain.CartonFit;
import com.stockflow.inventory.internal.domain.PutawayRanker;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery.CartonLoad;
import com.stockflow.inventory.internal.service.BinSuggestionInputs.Reserved;
import com.stockflow.warehouse.api.StorageLocationView;
import com.stockflow.warehouse.api.WarehouseService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The trial packing of one bin, to be drawn (owner decision 2026-12-04): the arrangement {@link BinPacker} finds for
 * what stands in the bin, what putaway trips hold a place for, and - for a putaway task - the task's carton. Read only:
 * nothing is stored, positions are one arrangement that exists, not where the cartons stand.
 *
 * <p>For a task the inputs are the ones the suggestions are ranked with (the task's carton left out of what stands,
 * every other trip's holds, the carton named {@link PutawayRanker#INCOMING_REF} as the ranker names it), and
 * {@code refusal} is {@link PutawayRanker#refusal} on them: the picture and the suggestion are one judgement.</p>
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
     */
    public record BinPackingView(String locationCode, BigDecimal widthM, BigDecimal lengthM, BigDecimal heightM,
                                 boolean drawable, boolean fits, BigDecimal fillPercent,
                                 PutawayRanker.Refusal refusal, List<PlacedCarton> placed, List<LeftCarton> left) {
    }

    private final WarehouseService warehouses;
    private final BinOccupancyQuery occupancy;
    private final BinSuggestionInputs inputs;
    private final PutawayService putaway;

    BinPackingService(WarehouseService warehouses, BinOccupancyQuery occupancy, BinSuggestionInputs inputs,
                      PutawayService putaway) {
        this.warehouses = warehouses;
        this.occupancy = occupancy;
        this.inputs = inputs;
        this.putaway = putaway;
    }

    /** A bin as it stands, with the places trips hold in it. 404 for an unknown code or one that is not a bin. */
    @Transactional(readOnly = true)
    public BinPackingView ofBin(String locationCode) {
        StorageLocationView bin = warehouses.findLocation(locationCode)
                .filter(location -> location.kind() == StorageLocationView.Kind.BIN)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOCATION_NOT_FOUND, "No bin " + locationCode));
        WarehouseScope.requireLocation(bin.locationCode());
        List<Drawn> cartons = new ArrayList<>(standing(bin.locationCode(), null));
        cartons.addAll(reserved(bin, null));
        return view(bin, cartons, null);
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
        Map<UUID, CartonLoad> loads = occupancy.loadsOf(ids);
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
        return reservedOf(bin, exceptTaskId).stream()
                .map(r -> new Drawn(r.lpn(), r.lpn(), r.sku(), Kind.RESERVED, r.carton())).toList();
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
                List.copyOf(left));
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
