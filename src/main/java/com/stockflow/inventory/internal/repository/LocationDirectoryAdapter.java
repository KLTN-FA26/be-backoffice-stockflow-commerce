package com.stockflow.inventory.internal.repository;

import com.stockflow.inventory.internal.domain.LocationDirectory;
import com.stockflow.inventory.internal.domain.LocationId;
import com.stockflow.warehouse.api.WarehouseService;
import org.springframework.stereotype.Repository;

/**
 * Asks {@code warehouse :: api} (issue #67): {@code StorageLocationView.usable()} already folds the
 * warehouse's and the shelf's status into the location's own, which is the part a direct read of
 * {@code warehouse.storage_location} got wrong — it saw a bin, not whether stock may go into it.
 */
@Repository
class LocationDirectoryAdapter implements LocationDirectory {

    private final WarehouseService warehouses;
    private final com.stockflow.warehouse.api.WalkingRoutes walkingRoutes;

    LocationDirectoryAdapter(WarehouseService warehouses, com.stockflow.warehouse.api.WalkingRoutes walkingRoutes) {
        this.warehouses = warehouses;
        this.walkingRoutes = walkingRoutes;
    }

    @Override
    public java.util.Optional<String> dispatchArea(String warehouseCode) {
        return warehouses.activeWarehouses().stream().filter(w -> w.prefix().equalsIgnoreCase(warehouseCode))
                .findFirst()
                .flatMap(w -> warehouses.areasOf(w.id(), com.stockflow.warehouse.api.StorageLocationView.AreaType.DISPATCH)
                        .stream().filter(com.stockflow.warehouse.api.StorageLocationView::usable)
                        .map(com.stockflow.warehouse.api.StorageLocationView::locationCode)
                        .min(java.util.Comparator.naturalOrder()));
    }

    @Override
    public java.util.Optional<String> quarantineArea(String warehouseCode) {
        return warehouses.activeWarehouses().stream().filter(w -> w.prefix().equalsIgnoreCase(warehouseCode))
                .findFirst()
                .flatMap(w -> warehouses.areasOf(w.id(),
                                com.stockflow.warehouse.api.StorageLocationView.AreaType.QUARANTINE)
                        .stream().filter(com.stockflow.warehouse.api.StorageLocationView::usable)
                        .map(com.stockflow.warehouse.api.StorageLocationView::locationCode)
                        .min(java.util.Comparator.naturalOrder()));
    }

    @Override
    public com.stockflow.inventory.internal.domain.StockAllocator.Distances walkingDistances(String warehouseCode,
            java.util.Collection<String> locations) {
        return warehouses.activeWarehouses().stream().filter(w -> w.prefix().equalsIgnoreCase(warehouseCode))
                .findFirst()
                .<com.stockflow.inventory.internal.domain.StockAllocator.Distances>map(
                        w -> walkingRoutes.distances(w.id(), locations)::between)
                .orElseGet(() -> com.stockflow.inventory.internal.domain.StockAllocator.manhattan(
                        standPoints(locations)));
    }

    @Override
    public java.util.Map<String, com.stockflow.inventory.internal.domain.StockAllocator.Point> standPoints(
            java.util.Collection<String> locations) {
        java.util.Map<String, com.stockflow.inventory.internal.domain.StockAllocator.Point> points =
                new java.util.HashMap<>();
        walkingRoutes.standPoints(locations).forEach((code, point) -> points.put(code,
                new com.stockflow.inventory.internal.domain.StockAllocator.Point(point.x(), point.y())));
        return points;
    }

    @Override
    public LocationState stateOf(LocationId location) {
        return warehouses.findLocation(location.code())
                .map(view -> view.usable() ? LocationState.USABLE : LocationState.UNUSABLE)
                .orElse(LocationState.UNKNOWN);
    }

    @Override
    public java.util.Map<String, java.util.UUID> pickable(java.util.Collection<String> locations) {
        return warehouses.pickableLocations(locations);
    }

    @Override
    public java.util.Optional<java.util.UUID> warehouseOf(LocationId location) {
        return warehouses.findLocation(location.code()).map(com.stockflow.warehouse.api.StorageLocationView::warehouseId);
    }

    @Override
    public boolean isStagingArea(LocationId location) {
        return warehouses.findLocation(location.code())
                .map(view -> view.areaType() == com.stockflow.warehouse.api.StorageLocationView.AreaType.STAGING)
                .orElse(false);
    }

    @Override
    public java.util.Set<String> stagingAreas() {
        return warehouses.areaLocationCodes(com.stockflow.warehouse.api.StorageLocationView.AreaType.STAGING);
    }

    @Override
    public boolean isQuarantineArea(LocationId location) {
        return warehouses.findLocation(location.code())
                .map(view -> view.areaType() == com.stockflow.warehouse.api.StorageLocationView.AreaType.QUARANTINE)
                .orElse(false);
    }

    @Override
    public boolean isOverflowArea(LocationId location) {
        return warehouses.findLocation(location.code())
                .map(view -> view.areaType() == com.stockflow.warehouse.api.StorageLocationView.AreaType.OVERFLOW)
                .orElse(false);
    }

    @Override
    public boolean isDispatchArea(LocationId location) {
        return warehouses.findLocation(location.code())
                .map(view -> view.areaType() == com.stockflow.warehouse.api.StorageLocationView.AreaType.DISPATCH)
                .orElse(false);
    }

    @Override
    public boolean isBin(LocationId location) {
        return warehouses.findLocation(location.code())
                .map(view -> view.kind() == com.stockflow.warehouse.api.StorageLocationView.Kind.BIN)
                .orElse(false);
    }
}
