package com.stockflow.warehouse.internal.repository;

import com.stockflow.common.domain.GeoPoint;
import com.stockflow.warehouse.internal.domain.Boundary;
import com.stockflow.warehouse.internal.domain.Segment;
import com.stockflow.warehouse.internal.domain.Warehouse;
import com.stockflow.warehouse.internal.domain.Zone;
import com.stockflow.warehouse.internal.entity.BoundaryJpaEntity;
import com.stockflow.warehouse.internal.entity.WarehouseJpaEntity;
import com.stockflow.warehouse.internal.entity.ZoneJpaEntity;

/** Entity to aggregate and back, for the flat aggregates of the map: warehouses, zones, boundaries. */
final class WarehousePersistenceMapper {

    private WarehousePersistenceMapper() {
    }

    static Warehouse toDomain(WarehouseJpaEntity entity) {
        return new Warehouse(entity.getId(), entity.getPrefix(), entity.getName(), entity.getAddress(),
                pointOf(entity), entity.getReturnAddress(), entity.getMapUnit(), entity.getMapWidth(),
                entity.getMapHeight(), entity.getStatus(), entity.getUtilizationFactor(), entity.getVersion(),
                entity.getCreatedAt());
    }

    static WarehouseJpaEntity toNewEntity(Warehouse warehouse) {
        WarehouseJpaEntity entity = new WarehouseJpaEntity(warehouse.id(), warehouse.prefix(), warehouse.name(),
                warehouse.address(), warehouse.returnAddress(), warehouse.mapUnit(),
                warehouse.mapWidth(), warehouse.mapHeight(), warehouse.status(), warehouse.utilizationFactor());
        entity.locate(GeoPoint.latitudeOf(warehouse.point()), GeoPoint.longitudeOf(warehouse.point()),
                GeoPoint.sourceOf(warehouse.point()));
        return entity;
    }

    static void apply(Warehouse warehouse, WarehouseJpaEntity entity) {
        entity.apply(warehouse.name(), warehouse.address(), warehouse.returnAddress(),
                warehouse.mapWidth(), warehouse.mapHeight(), warehouse.status(), warehouse.utilizationFactor());
        entity.locate(GeoPoint.latitudeOf(warehouse.point()), GeoPoint.longitudeOf(warehouse.point()),
                GeoPoint.sourceOf(warehouse.point()));
    }

    /** Rehydration trusts the row: {@code ck_warehouse_address_geo} already checked it whole and inside Vietnam. */
    static GeoPoint pointOf(WarehouseJpaEntity entity) {
        return entity.getLatitude() == null ? null : new GeoPoint(entity.getLatitude(), entity.getLongitude(),
                GeoPoint.Source.valueOf(entity.getGeoSource()));
    }

    static Zone toDomain(ZoneJpaEntity entity) {
        return new Zone(entity.getId(), entity.getWarehouseId(), entity.getName(), entity.getColor(),
                entity.getVersion());
    }

    static ZoneJpaEntity toNewEntity(Zone zone) {
        return new ZoneJpaEntity(zone.id(), zone.warehouseId(), zone.name(), zone.color());
    }

    static void apply(Zone zone, ZoneJpaEntity entity) {
        entity.apply(zone.name(), zone.color());
    }

    static Boundary toDomain(BoundaryJpaEntity entity) {
        return new Boundary(entity.getId(), entity.getWarehouseId(), entity.getType(),
                new Segment(entity.getStartX(), entity.getStartY(), entity.getEndX(), entity.getEndY()),
                entity.isPassable(), entity.getOperationalStatus(), entity.getVersion());
    }

    static BoundaryJpaEntity toNewEntity(Boundary boundary) {
        Segment s = boundary.segment();
        return new BoundaryJpaEntity(boundary.id(), boundary.warehouseId(), boundary.type(), s.startX(), s.startY(),
                s.endX(), s.endY(), boundary.passable(), boundary.operationalStatus());
    }

    static void apply(Boundary boundary, BoundaryJpaEntity entity) {
        Segment s = boundary.segment();
        entity.apply(boundary.type(), s.startX(), s.startY(), s.endX(), s.endY(), boundary.passable(),
                boundary.operationalStatus());
    }
}
