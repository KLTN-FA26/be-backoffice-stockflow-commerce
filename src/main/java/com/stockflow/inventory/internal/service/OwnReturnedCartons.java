package com.stockflow.inventory.internal.service;

import com.stockflow.common.domain.Sku;
import com.stockflow.inventory.internal.domain.CycleCountRepository;
import com.stockflow.inventory.internal.domain.LocationDirectory;
import com.stockflow.inventory.internal.domain.StockAllocator;
import com.stockflow.inventory.internal.domain.StockPackage;
import com.stockflow.inventory.internal.domain.StockPackageId;
import com.stockflow.inventory.internal.domain.StockPackageRepository;
import com.stockflow.inventory.internal.repository.DispatchReturnQueries;
import com.stockflow.warehouse.api.PutawayTasks;
import com.stockflow.warehouse.api.PutawayTrips;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * WF-05 redelivery (team decision 2026-12-02): the cartons a carrier brought back for an order that wait, AVAILABLE, in
 * the dispatch area they left from. A dispatch area is not pickable, so these cartons are in no promise and in no other
 * order's pool ({@link PickableStock}); for their own order's redelivery they are the first stock to take - delivered
 * again straight from the dispatch area, putting them away first being optional.
 *
 * <p>A carton counts while it stands in a DISPATCH area of the warehouse, is held for nobody, no recount froze it, and no
 * open putaway trip carries it (the clerk is putting it away: it is taken from the bin afterwards instead). Read as
 * aggregates, before any carton is locked; the allocation locks and checks each again.</p>
 */
@Component
class OwnReturnedCartons {

    private final DispatchReturnQueries queries;
    private final StockPackageRepository stockPackages;
    private final LocationDirectory locations;
    private final CycleCountRepository cycleCounts;
    private final PutawayTasks putawayTasks;
    private final PutawayTrips trips;

    OwnReturnedCartons(DispatchReturnQueries queries, StockPackageRepository stockPackages,
                       LocationDirectory locations, CycleCountRepository cycleCounts, PutawayTasks putawayTasks,
                       PutawayTrips trips) {
        this.queries = queries;
        this.stockPackages = stockPackages;
        this.locations = locations;
        this.cycleCounts = cycleCounts;
        this.putawayTasks = putawayTasks;
        this.trips = trips;
    }

    /** The order's returned cartons of {@code sku} waiting in a dispatch area of {@code warehouseCode}, by LPN. */
    List<StockAllocator.Candidate> candidates(UUID orderId, Sku sku, String warehouseCode) {
        List<StockPackage> found = cartons(orderId, warehouseCode).stream()
                .filter(carton -> carton.sku().equals(sku)).toList();
        if (found.isEmpty()) {
            return List.of();
        }
        Set<StockPackageId> frozen = frozen(sku);
        return found.stream().filter(carton -> !frozen.contains(carton.id()))
                .map(carton -> new StockAllocator.Candidate(carton.id(), carton.location(), carton.lotNumber(),
                        carton.stockStatus(), carton.nominalQty(), carton.receivedAt()))
                .toList();
    }

    /** The LPNs among {@code lpns} that wait for order {@code orderId} in a dispatch area, as {@link #candidates}. */
    Set<String> lpnsAtDispatch(UUID orderId, java.util.Collection<String> lpns) {
        Set<String> wanted = Set.copyOf(lpns);
        return cartons(orderId, null).stream().map(StockPackage::lpn).filter(wanted::contains)
                .collect(Collectors.toUnmodifiableSet());
    }

    private List<StockPackage> cartons(UUID orderId, String warehouseCode) {
        List<UUID> ids = queries.returnedFor(orderId);
        if (ids.isEmpty()) {
            return List.of();
        }
        return stockPackages.findAllById(ids.stream().map(StockPackageId::new).toList()).stream()
                .filter(carton -> carton.location() != null && locations.isDispatchArea(carton.location()))
                .filter(carton -> warehouseCode == null || carton.location().warehouseCode().equals(warehouseCode))
                .filter(carton -> !carton.isHeld())
                .filter(carton -> putawayTasks.openTaskOf(carton.id().value())
                        .flatMap(task -> trips.openTripCarrying(task.id())).isEmpty())
                .sorted(Comparator.comparing(StockPackage::lpn))
                .toList();
    }

    private Set<StockPackageId> frozen(Sku sku) {
        return cycleCounts.frozen(List.of(sku.code())).stream()
                .map(layer -> new StockPackageId(layer.stockPackageId())).collect(Collectors.toSet());
    }
}
