package com.stockflow.inventory.internal.repository;

import com.stockflow.inventory.internal.domain.WarehouseDirectory;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

/** Asks {@code warehouse :: api} for the prefix, like {@link LocationDirectoryAdapter} asks for locations. */
@Repository
class WarehouseDirectoryAdapter implements WarehouseDirectory {

    private final WarehouseService warehouses;

    WarehouseDirectoryAdapter(WarehouseService warehouses) {
        this.warehouses = warehouses;
    }

    @Override
    public Optional<String> prefixOf(UUID warehouseId) {
        return warehouses.findWarehouse(warehouseId).map(WarehouseView::prefix);
    }

    @Override
    public java.util.Map<String, UUID> warehousesOf(java.util.Collection<String> locationCodes) {
        java.util.Map<String, UUID> warehouseOf = new java.util.HashMap<>();
        warehouses.findLocations(locationCodes).forEach(l -> warehouseOf.put(l.locationCode(), l.warehouseId()));
        return warehouseOf;
    }

    // shortcut: active warehouses only, so a deactivated one still holding stock shows no name; add a by-prefix
    // lookup to warehouse :: api if that ever happens.
    @Override
    public java.util.Map<String, String> namesByPrefix() {
        java.util.Map<String, String> names = new java.util.HashMap<>();
        warehouses.activeWarehouses().forEach(w -> names.put(w.prefix(), w.name()));
        return names;
    }
}
