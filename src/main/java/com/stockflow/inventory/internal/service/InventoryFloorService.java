package com.stockflow.inventory.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.inventory.api.InventoryFloorQueries;
import com.stockflow.inventory.internal.repository.StockFloorReads;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * {@link InventoryFloorQueries}: the putaway list and the open trip are the screens' own reads
 * ({@link PutawayService#list}, {@link PutawayTripService#current}); a counter's counts and a person's shift are read
 * here, in one statement each.
 */
@Service
class InventoryFloorService implements InventoryFloorQueries {

    private final PutawayService putaway;
    private final PutawayTripService trips;
    private final StockFloorReads reads;
    private final WarehouseService warehouses;

    InventoryFloorService(PutawayService putaway, PutawayTripService trips, StockFloorReads reads,
                          WarehouseService warehouses) {
        this.putaway = putaway;
        this.trips = trips;
        this.reads = reads;
        this.warehouses = warehouses;
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<PutawayCard> putawayWaiting(UUID warehouseId, int limit) {
        return putaway.list(warehouseId, null, "PENDING", 0, limit).map(task -> new PutawayCard(task.id(),
                task.goodsReceiptId(), task.lpn(), task.sku(), task.lotNumber(), task.quantity(),
                task.sourceLocationCode(), task.source() == null ? null : task.source().name()));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PutawayTripCard> openTripOf(UUID userId, UUID warehouseId) {
        return trips.current(userId).filter(trip -> warehouseId.equals(trip.warehouseId()))
                .map(InventoryFloorService::card);
    }

    private static PutawayTripCard card(PutawayTripService.TripView trip) {
        List<PutawayTripService.CartonView> cartons = trip.cartons() == null ? List.of() : trip.cartons();
        Set<String> onCart = cartons.stream().filter(carton -> "ON_CART".equals(carton.status()))
                .map(PutawayTripService.CartonView::lpn).collect(java.util.stream.Collectors.toSet());
        PutawayTripCard.Stop next = trip.stops() == null ? null : trip.stops().stream()
                .map(stop -> new PutawayTripCard.Stop(stop.sequence(), stop.locationCode(),
                        stop.lpns().stream().filter(onCart::contains).toList()))
                .filter(stop -> !stop.lpns().isEmpty()).findFirst().orElse(null);
        return new PutawayTripCard(trip.id(), trip.status(), trip.startedAt(), trip.lastActivityAt(),
                cartons.size(), onCart.size(), count(cartons, "PLACED"), count(cartons, "RETURNED"), next);
    }

    private static int count(List<PutawayTripService.CartonView> cartons, String status) {
        return (int) cartons.stream().filter(carton -> status.equals(carton.status())).count();
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<CountCard> countsAssignedTo(UUID userId, UUID warehouseId, int limit) {
        List<CountCard> cards = reads.countsAssignedTo(userId, warehouseId, limit);
        long total = cards.size() < limit ? cards.size() : reads.countAssignedTo(userId, warehouseId);
        return PageResponse.of(cards, 0, limit, total);
    }

    @Override
    @Transactional(readOnly = true)
    public Shift shiftOf(UUID userId, UUID warehouseId, Instant from, Instant to) {
        WarehouseView warehouse = warehouses.findWarehouse(warehouseId).orElseThrow(() ->
                new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND, "No warehouse " + warehouseId));
        return reads.shiftOf(userId, warehouseId, warehouse.prefix(), from, to);
    }
}
