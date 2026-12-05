package com.stockflow.warehouse.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.GeoPoint;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ConflictException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.warehouse.internal.domain.CodePart;
import com.stockflow.warehouse.internal.domain.Warehouse;
import com.stockflow.warehouse.internal.domain.WarehouseRepository;
import com.stockflow.warehouse.internal.domain.WarehouseStatus;
import com.stockflow.warehouse.internal.domain.Zone;
import com.stockflow.warehouse.internal.domain.ZoneRepository;
import com.stockflow.warehouse.internal.repository.LayoutReadRepository;
import com.stockflow.warehouse.internal.repository.WarehouseSearchRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * The transaction boundary of map administration. Orchestration only: load, call the aggregate,
 * save. The rules live in {@link Warehouse} and {@link Zone}.
 *
 * <p>Uniqueness (prefix, zone name) is checked before writing for a precise message. Two
 * registrations racing past the prefix check are caught by the unique constraint, which the adapter
 * translates into the same error code. Zone names are compared ignoring case, which the constraint
 * does not, so they are checked under the warehouse lock instead.</p>
 *
 * <p>Every change is {@link Auditable}: who registered, resized, deactivated a warehouse or renamed a
 * zone is not recoverable from the rows, which keep only the last writer.</p>
 */
@Service
@Transactional
class WarehouseLayoutServiceImpl implements WarehouseLayoutService {

    private static final SortWhitelist SORT = SortWhitelist
            .of("prefix", "name", "createdAt")
            .withDefaultUpdated();

    private final WarehouseRepository warehouses;
    private final WarehouseSearchRepository warehouseSearch;
    private final ZoneRepository zones;
    private final LayoutReadRepository layoutRead;
    private final EmptyBeforeInactive emptyBeforeInactive;

    WarehouseLayoutServiceImpl(WarehouseRepository warehouses, WarehouseSearchRepository warehouseSearch,
                               ZoneRepository zones, LayoutReadRepository layoutRead,
                               EmptyBeforeInactive emptyBeforeInactive) {
        this.warehouses = warehouses;
        this.warehouseSearch = warehouseSearch;
        this.zones = zones;
        this.layoutRead = layoutRead;
        this.emptyBeforeInactive = emptyBeforeInactive;
    }

    /**
     * Audited under the prefix: there is no id before the call, and the prefix is unique and never
     * changes. Upper-cased as {@link CodePart} stores it, so "hcm" and "HCM" are one resource.
     */
    @Override
    @Auditable(action = AuditAction.CREATE, resourceType = "warehouse",
            resourceId = "#command.prefix()?.toUpperCase(T(java.util.Locale).ROOT)",
            details = "{warehouseId: #result?.id(), name: #command.name(), address: #command.address(), "
                    + "latitude: #result?.latitude(), longitude: #result?.longitude(), geoSource: #result?.geoSource(), "
                    + "returnAddress: #command.returnAddress(), mapUnit: #command.mapUnit(), "
                    + "mapWidth: #command.mapWidth(), mapHeight: #command.mapHeight()}")
    public WarehouseSummary register(RegisterWarehouseCommand command) {
        String prefix = CodePart.of(command.prefix(), CodePart.PREFIX_MAX_LENGTH).value();
        if (warehouses.existsByPrefix(prefix)) {
            throw new ConflictException(ErrorCode.WAREHOUSE_PREFIX_ALREADY_EXISTS,
                    "Prefix " + prefix + " is already used by another warehouse");
        }
        Warehouse warehouse = Warehouse.register(Identifiers.newId(), prefix, command.name(),
                command.address(), point(command.latitude(), command.longitude(), command.geoSource()),
                command.returnAddress(), command.mapUnit(), command.mapWidth(), command.mapHeight());
        return toSummary(warehouses.save(warehouse));
    }

    /**
     * Under the warehouse lock, as every write of the row. Two people setting it at once: the lock serialises them and
     * the second finds the point set (409 WAREHOUSE_ADDRESS_LOCKED, or OPTIMISTIC_LOCK on its stale version);
     * {@code tg_warehouse_address_set_once} is the last defence.
     */
    @Override
    @Auditable(action = AuditAction.UPDATE, resourceType = "warehouse", resourceId = "#command.warehouseId()",
            details = "{prefix: #result?.prefix(), address: #result?.address(), latitude: #result?.latitude(), "
                    + "longitude: #result?.longitude(), geoSource: #result?.geoSource()}")
    public WarehouseSummary setAddress(SetWarehouseAddressCommand command) {
        Warehouse warehouse = WarehouseLocks.lock(warehouses, command.warehouseId());
        warehouse.setAddressOnce(command.address(),
                point(command.latitude(), command.longitude(), command.geoSource()), command.expectedVersion());
        return toSummary(warehouses.save(warehouse));
    }

    /**
     * Takes the warehouse lock before reading how far the layout reaches, so no shelf or area can be
     * placed beyond the new edge between the check and the commit. The audit entry names the utilization
     * factor as it stands afterwards (read from the result), because a request may leave it out and keep it.
     */
    @Override
    @Auditable(action = AuditAction.UPDATE, resourceType = "warehouse", resourceId = "#command.warehouseId()",
            details = "{prefix: #result?.prefix(), name: #command.name(), address: #command.address(), "
                    + "returnAddress: #command.returnAddress(), mapWidth: #command.mapWidth(), "
                    + "mapHeight: #command.mapHeight(), utilizationFactor: #result?.utilizationFactor()}")
    public WarehouseSummary update(UpdateWarehouseCommand command) {
        Warehouse warehouse = WarehouseLocks.lock(warehouses, command.warehouseId());
        warehouse.updateDetails(command.name(), command.address(), command.returnAddress(),
                command.expectedVersion());
        warehouse.resizeMap(command.mapWidth(), command.mapHeight(),
                warehouses.findOccupiedExtent(warehouse.id()));
        if (command.utilizationFactor() != null) {
            warehouse.changeUtilizationFactor(command.utilizationFactor());
        }
        return toSummary(warehouses.save(warehouse));
    }

    @Override
    @Auditable(action = AuditAction.TRANSITION, resourceType = "warehouse", resourceId = "#warehouseId",
            details = "{prefix: #result?.prefix(), status: #result?.status()}")
    public WarehouseSummary activate(UUID warehouseId) {
        Warehouse warehouse = require(warehouseId);
        warehouse.activate();
        return toSummary(warehouses.save(warehouse));
    }

    @Override
    @Auditable(action = AuditAction.TRANSITION, resourceType = "warehouse", resourceId = "#warehouseId",
            details = "{prefix: #result?.prefix(), status: #result?.status()}")
    public WarehouseSummary deactivate(UUID warehouseId) {
        // Under the map's lock, so no bin or area is added while the warehouse's locations are read.
        Warehouse warehouse = WarehouseLocks.lock(warehouses, warehouseId);
        if (warehouse.status() != WarehouseStatus.INACTIVE) {
            emptyBeforeInactive.require(warehouses.findLocationCodes(warehouse.id()), "warehouse " + warehouse.prefix());
        }
        warehouse.deactivate();
        return toSummary(warehouses.save(warehouse));
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<WarehouseSummary> list(ListWarehousesQuery query) {
        var pageable = Pages.of(query.page(), query.size(), SORT.parse(query.sort()));
        return Pages.toResponse(warehouseSearch.search(query.search(), query.status(), pageable)
                .map(WarehouseLayoutServiceImpl::toSummary));
    }

    @Override
    @Transactional(readOnly = true)
    public WarehouseSummary get(UUID warehouseId) {
        return toSummary(require(warehouseId));
    }

    /**
     * Audited under the warehouse id: the zone's own id is minted inside the call, and the
     * warehouse is what says where the zone was added. Its later edits are under the zone id.
     *
     * <p>Takes the warehouse lock, like every map write: the name check below reads the other zones,
     * and two requests for "Cups" and "cups" must not both read them before either has written.</p>
     */
    @Override
    @Auditable(action = AuditAction.CREATE, resourceType = "zone", resourceId = "#command.warehouseId()",
            details = "{zoneId: #result?.id(), name: #command.name(), color: #command.color()}")
    public ZoneSummary createZone(CreateZoneCommand command) {
        WarehouseLocks.lock(warehouses, command.warehouseId());
        Zone zone = Zone.create(Identifiers.newId(), command.warehouseId(), command.name(), command.color());
        requireNameFree(zone);
        return toSummary(zones.save(zone));
    }

    @Override
    @Auditable(action = AuditAction.UPDATE, resourceType = "zone", resourceId = "#command.zoneId()",
            details = "{name: #command.name(), color: #command.color()}")
    public ZoneSummary updateZone(UpdateZoneCommand command) {
        WarehouseLocks.lockOwner(warehouses, zones.findWarehouseIdOf(command.zoneId()),
                () -> zoneNotFound(command.zoneId()));
        Zone zone = zones.findById(command.zoneId()).orElseThrow(() -> zoneNotFound(command.zoneId()));
        zone.update(command.name(), command.color(), command.expectedVersion());
        requireNameFree(zone);
        return toSummary(zones.save(zone));
    }

    @Override
    @Transactional(readOnly = true)
    public List<ZoneSummary> listZones(UUID warehouseId) {
        if (!warehouses.existsById(warehouseId)) {
            throw warehouseNotFound(warehouseId);
        }
        return zones.findByWarehouseId(warehouseId).stream()
                .map(WarehouseLayoutServiceImpl::toSummary)
                .toList();
    }

    /**
     * One query per table, each filtered by the warehouse, put together in memory. Not locked, and
     * not one snapshot: under {@code READ COMMITTED} each query sees what was committed when it ran,
     * so a shelf created between two of them may come without its levels (a level or bin whose parent
     * was not read is dropped, never shown floating). The next read is whole; a map is redrawn often.
     */
    @Override
    @Transactional(readOnly = true)
    public WarehouseLayout layoutOf(UUID warehouseId) {
        var warehouse = layoutRead.findWarehouse(warehouseId).orElseThrow(() -> warehouseNotFound(warehouseId));
        return WarehouseLayout.assemble(warehouse, layoutRead.findZones(warehouseId),
                layoutRead.findShelves(warehouseId), layoutRead.findLevels(warehouseId),
                layoutRead.findBins(warehouseId), layoutRead.findAreas(warehouseId),
                layoutRead.findBoundaries(warehouseId));
    }

    /**
     * Another zone of the same warehouse with this name, ignoring case: "Cups" and "cups" side by
     * side on one map read as the same zone. The zone itself keeping, or re-casing, its own name is
     * fine. Compared in Java over the warehouse's handful of zones rather than with SQL
     * {@code upper()}, whose result for accented letters depends on the database's locale.
     *
     * <p>Race-free because both callers hold the warehouse lock. {@code uk_zone_warehouse_name} is
     * case-sensitive, so the database alone would stop only an exact duplicate.</p>
     */
    private void requireNameFree(Zone zone) {
        zones.findByWarehouseId(zone.warehouseId()).stream()
                .filter(other -> !other.id().equals(zone.id()))
                .filter(other -> other.name().equalsIgnoreCase(zone.name()))
                .findAny()
                .ifPresent(other -> {
                    throw new ConflictException(ErrorCode.ZONE_NAME_ALREADY_EXISTS,
                            "The warehouse already has a zone named " + zone.name());
                });
    }

    /** Null when all three are absent; a half point, one outside Vietnam or another source is a 400. */
    private static GeoPoint point(java.math.BigDecimal latitude, java.math.BigDecimal longitude, String geoSource) {
        try {
            return GeoPoint.ofNullable(latitude, longitude, geoSource);
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, invalid.getMessage());
        }
    }

    private Warehouse require(UUID warehouseId) {
        return warehouses.findById(warehouseId).orElseThrow(() -> warehouseNotFound(warehouseId));
    }

    private static BusinessException warehouseNotFound(UUID warehouseId) {
        return WarehouseLocks.warehouseNotFound(warehouseId);
    }

    private static BusinessException zoneNotFound(UUID zoneId) {
        return new BusinessException(ErrorCode.ZONE_NOT_FOUND, "Zone " + zoneId + " not found");
    }

    private static WarehouseSummary toSummary(Warehouse warehouse) {
        return new WarehouseSummary(warehouse.id(), warehouse.prefix(), warehouse.name(),
                warehouse.address(), GeoPoint.latitudeOf(warehouse.point()), GeoPoint.longitudeOf(warehouse.point()),
                GeoPoint.sourceOf(warehouse.point()), warehouse.returnAddress(), warehouse.mapUnit(),
                warehouse.mapWidth(), warehouse.mapHeight(), warehouse.status(), warehouse.utilizationFactor(),
                warehouse.version(), warehouse.createdAt());
    }

    private static ZoneSummary toSummary(Zone zone) {
        return new ZoneSummary(zone.id(), zone.warehouseId(), zone.name(), zone.color(), zone.version());
    }
}
