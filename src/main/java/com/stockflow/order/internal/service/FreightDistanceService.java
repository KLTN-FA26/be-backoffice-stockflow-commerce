package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.GeoPoint;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.customer.api.RoadDistances;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.internal.domain.FreightDistancePricing;
import com.stockflow.order.internal.entity.FreightOriginJpaEntity;
import com.stockflow.order.internal.repository.FreightOriginJpaRepository;
import com.stockflow.order.internal.repository.FreightRoadDistanceJpaRepository;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The road distance a shipping fee is priced on (pricing plan 2026-12-03 section 2.2): from the point a warehouse's trucks
 * leave ({@code ordering.freight_origin}, which the Sales Manager picks from a Goong suggestion) to the delivery address's
 * point, by Goong's distance matrix, kept per point pair so a pair is asked once.
 *
 * <p><b>No transaction around the call.</b> {@link #roadDistance} reads the pair kept in one short statement, asks Goong
 * with no connection held (up to the read timeout), and keeps the answer in a transaction of its own, as the carrier
 * booking does: a slow map provider must not hold a pool connection for every salesperson waiting on it.</p>
 *
 * <p>Nothing here fails for want of a distance: no origin, no destination point, or Goong unavailable each answer a
 * status, and Sales choose the band by hand (plan 2.2).</p>
 */
@Service
public class FreightDistanceService {

    private final FreightOriginJpaRepository origins;
    private final FreightRoadDistanceJpaRepository distances;
    private final RoadDistances roads;
    private final WarehouseService warehouses;
    private final IdentityService identity;
    private final TransactionTemplate tx;
    private final Clock clock;

    FreightDistanceService(FreightOriginJpaRepository origins, FreightRoadDistanceJpaRepository distances,
                           RoadDistances roads, WarehouseService warehouses, IdentityService identity,
                           TransactionTemplate tx, Clock clock) {
        this.origins = origins;
        this.distances = distances;
        this.roads = roads;
        this.warehouses = warehouses;
        this.identity = identity;
        this.tx = tx;
        this.clock = clock;
    }

    /** How a distance was had, or why not. */
    public enum Status {
        /** Goong's road distance, asked now or kept from before. */
        ROAD,
        /** The warehouse has no departure point yet: the Sales Manager sets one. */
        NO_ORIGIN,
        /** The delivery address has no point (typed by hand, not picked from a suggestion). */
        NO_DESTINATION,
        /** Goong is not configured, did not answer, or knows no route. */
        UNAVAILABLE
    }

    /** @param km one decimal, the figure priced and shown; null unless {@code status} is ROAD */
    public record Distance(Status status, BigDecimal km, Integer metres) {
    }

    /**
     * A warehouse and the point its trucks leave from.
     *
     * @param point null while none is set
     */
    public record OriginView(UUID warehouseId, String warehouseCode, String warehouseName, String address,
                             GeoPoint point, Long version, Instant updatedAt, String updatedByName) {
    }

    /** Every warehouse in use, with its departure point or none. */
    @Transactional(readOnly = true)
    public List<OriginView> origins() {
        List<WarehouseView> active = warehouses.activeWarehouses();
        Map<UUID, FreightOriginJpaEntity> set = origins.findAllById(active.stream().map(WarehouseView::id).toList())
                .stream().collect(Collectors.toMap(FreightOriginJpaEntity::getId, o -> o));
        Set<UUID> people = set.values().stream().map(FreightOriginJpaEntity::getUpdatedBy).collect(Collectors.toSet());
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identity.displayNames(people);
        return active.stream().map(w -> view(w, set.get(w.id()), names)).toList();
    }

    /**
     * Sets where a warehouse's trucks leave from, as a Goong suggestion gave it.
     *
     * @param expectedVersion the version read; null when the warehouse had no point
     * @throws BusinessException {@code WAREHOUSE_NOT_FOUND}; {@code VALIDATION_FAILED} for a point outside Vietnam or
     *         from another source; {@code OPTIMISTIC_LOCK} when someone set it since
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "freight-origin", resourceId = "#warehouseId")
    public OriginView setOrigin(UUID warehouseId, Long expectedVersion, String address, BigDecimal latitude,
                                BigDecimal longitude, String geoSource, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        WarehouseView warehouse = warehouses.findWarehouse(warehouseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND));
        GeoPoint point;
        try {
            point = GeoPoint.ofNullable(latitude, longitude, geoSource);
        } catch (IllegalArgumentException outside) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, outside.getMessage());
        }
        if (point == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "latitude, longitude and geoSource are required");
        }
        Optional<FreightOriginJpaEntity> existing = origins.findById(warehouseId);
        long version = existing.map(FreightOriginJpaEntity::getVersion).orElse(-1L);
        if (expectedVersion == null ? existing.isPresent() : expectedVersion != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK);
        }
        FreightOriginJpaEntity row = existing.orElseGet(() -> new FreightOriginJpaEntity(warehouseId));
        String text = address == null || address.isBlank() ? null : address.strip();
        // Pricing round 2 item 9: every change of a departure point is kept (append-only), before and after.
        String addressBefore = existing.map(FreightOriginJpaEntity::getAddress).orElse(null);
        BigDecimal latitudeBefore = existing.map(FreightOriginJpaEntity::getLatitude).orElse(null);
        BigDecimal longitudeBefore = existing.map(FreightOriginJpaEntity::getLongitude).orElse(null);
        row.apply(text, point.latitude(), point.longitude(), point.source().name(), actor);
        FreightOriginJpaEntity saved = origins.saveAndFlush(row);
        if (changes != null) {
            changes.keep(Identifiers.newId(), warehouseId, addressBefore, latitudeBefore, longitudeBefore, text,
                    point.latitude(), point.longitude(), actor, clock.instant());
        }
        return view(warehouse, saved, identity.displayNames(Set.of(actor)));
    }

    /**
     * The road distance from {@code warehouseId}'s departure point to {@code destination}. Not transactional on purpose
     * (class comment).
     *
     * @param destination null when the address has no point
     */
    public Distance roadDistance(UUID warehouseId, GeoPoint destination) {
        Objects.requireNonNull(warehouseId, "warehouseId");
        if (destination == null) {
            return new Distance(Status.NO_DESTINATION, null, null);
        }
        Optional<FreightOriginJpaEntity> origin = origins.findById(warehouseId);
        if (origin.isEmpty()) {
            return new Distance(Status.NO_ORIGIN, null, null);
        }
        GeoPoint from = new GeoPoint(origin.get().getLatitude(), origin.get().getLongitude(), GeoPoint.Source.GOONG);
        Optional<Integer> kept = distances.findPair(from.latitude(), from.longitude(), destination.latitude(),
                destination.longitude()).map(d -> d.getDistanceM());
        if (kept.isPresent()) {
            return road(kept.get());
        }
        OptionalInt asked = roads.metres(from, destination);
        if (asked.isEmpty()) {
            return new Distance(Status.UNAVAILABLE, null, null);
        }
        int metres = asked.getAsInt();
        tx.executeWithoutResult(status -> distances.keep(Identifiers.newId(), from.latitude(), from.longitude(),
                destination.latitude(), destination.longitude(), metres, clock.instant()));
        return road(metres);
    }

    /**
     * Pricing round 2 item 9: what a budget estimate keeps of the departure point it was asked from, so one asked from
     * a point since moved, set or never set is stale at the send: {@code lat,lng} at 6 decimals, or {@code none}.
     */
    @Transactional(readOnly = true)
    public String originKey(UUID warehouseId) {
        return origins.findById(warehouseId).map(o -> o.getLatitude().setScale(GeoPoint.SCALE,
                        java.math.RoundingMode.HALF_UP).toPlainString() + ","
                        + o.getLongitude().setScale(GeoPoint.SCALE, java.math.RoundingMode.HALF_UP).toPlainString())
                .orElse("none");
    }

    /** One change of a warehouse's departure point (item 9), newest first. */
    public record OriginChange(UUID warehouseId, String addressBefore, BigDecimal latitudeBefore,
                               BigDecimal longitudeBefore, String addressAfter, BigDecimal latitudeAfter,
                               BigDecimal longitudeAfter, UUID changedBy, String changedByName, Instant changedAt) {
    }

    /** The log of departure point changes, newest first, at most {@code limit} (item 9). */
    @Transactional(readOnly = true)
    public List<OriginChange> originChanges(int limit) {
        if (changes == null) {
            return List.of();
        }
        List<com.stockflow.order.internal.entity.FreightOriginChangeJpaEntity> rows =
                changes.newest(Math.max(1, Math.min(limit, 200)));
        Set<UUID> people = rows.stream().map(r -> r.getChangedBy()).collect(Collectors.toSet());
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identity.displayNames(people);
        return rows.stream().map(r -> new OriginChange(r.getWarehouseId(), r.getAddressBefore(),
                r.getLatitudeBefore(), r.getLongitudeBefore(), r.getAddressAfter(), r.getLatitudeAfter(),
                r.getLongitudeAfter(), r.getChangedBy(), names.get(r.getChangedBy()), r.getChangedAt())).toList();
    }

    /** The log of departure point changes; set after construction. */
    private com.stockflow.order.internal.repository.FreightOriginChangeJpaRepository changes;

    @org.springframework.beans.factory.annotation.Autowired
    void originChanges(com.stockflow.order.internal.repository.FreightOriginChangeJpaRepository changes) {
        this.changes = changes;
    }

    private static Distance road(int metres) {

        return new Distance(Status.ROAD, FreightDistancePricing.kilometres(metres), metres);
    }

    private static OriginView view(WarehouseView warehouse, FreightOriginJpaEntity row, Map<UUID, String> names) {
        if (row == null) {
            return new OriginView(warehouse.id(), warehouse.prefix(), warehouse.name(), null, null, null, null, null);
        }
        GeoPoint point = new GeoPoint(row.getLatitude(), row.getLongitude(), GeoPoint.Source.valueOf(row.getGeoSource()));
        Instant at = row.getLastModifiedAt() != null ? row.getLastModifiedAt() : row.getCreatedAt();
        return new OriginView(warehouse.id(), warehouse.prefix(), warehouse.name(), row.getAddress(), point,
                row.getVersion(), at, names.get(row.getUpdatedBy()));
    }
}
