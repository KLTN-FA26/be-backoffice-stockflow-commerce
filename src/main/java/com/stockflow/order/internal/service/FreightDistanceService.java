package com.stockflow.order.internal.service;

import com.stockflow.common.domain.GeoPoint;
import com.stockflow.common.id.Identifiers;
import com.stockflow.customer.api.RoadDistances;
import com.stockflow.order.internal.domain.FreightDistancePricing;
import com.stockflow.order.internal.repository.FreightRoadDistanceJpaRepository;
import com.stockflow.warehouse.api.WarehouseService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;

/**
 * The road distance a shipping fee is priced on (pricing plan 2026-12-03 section 2.2): from the point of the warehouse's
 * address (D146: a Goong suggestion or a dragged pin, set once with the address, {@code warehouse :: api}
 * {@link WarehouseService#addressPoint}) to the delivery address's point, by Goong's distance matrix, kept per point pair
 * so a pair is asked once.
 *
 * <p><b>No transaction around the call.</b> {@link #roadDistance} reads the pair kept in one short statement, asks Goong
 * with no connection held (up to the read timeout), and keeps the answer in a transaction of its own, as the carrier
 * booking does: a slow map provider must not hold a pool connection for every salesperson waiting on it.</p>
 *
 * <p>Nothing here fails for want of a distance: a warehouse with no point yet, no destination point, or Goong
 * unavailable each answer a status, and Sales choose the band by hand (plan 2.2).</p>
 */
@Service
public class FreightDistanceService {

    private final FreightRoadDistanceJpaRepository distances;
    private final RoadDistances roads;
    private final WarehouseService warehouses;
    private final TransactionTemplate tx;
    private final Clock clock;

    FreightDistanceService(FreightRoadDistanceJpaRepository distances, RoadDistances roads,
                           WarehouseService warehouses, TransactionTemplate tx, Clock clock) {
        this.distances = distances;
        this.roads = roads;
        this.warehouses = warehouses;
        this.tx = tx;
        this.clock = clock;
    }

    /** How a distance was had, or why not. */
    public enum Status {
        /** Goong's road distance, asked now or kept from before. */
        ROAD,
        /**
         * The warehouse's address has no point yet (registered before D146): it is set once on the warehouse. The name
         * stays, as stored estimates and the screens know it.
         */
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
     * The road distance from the point of {@code warehouseId}'s address to {@code destination}. Not transactional on purpose
     * (class comment).
     *
     * @param destination null when the address has no point
     */
    public Distance roadDistance(UUID warehouseId, GeoPoint destination) {
        Objects.requireNonNull(warehouseId, "warehouseId");
        if (destination == null) {
            return new Distance(Status.NO_DESTINATION, null, null);
        }
        Optional<GeoPoint> origin = warehouses.addressPoint(warehouseId);
        if (origin.isEmpty()) {
            return new Distance(Status.NO_ORIGIN, null, null);
        }
        GeoPoint from = origin.get();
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
     * Pricing round 2 item 9: what an estimate keeps of the point it was asked from, so one asked before the warehouse's
     * address was set once is stale at the send: {@code lat,lng} at 6 decimals, or {@code none}. The same string as
     * when it was read from the freight origin: V20270324000100 copied the points numeric(9,6) to numeric(9,6).
     */
    @Transactional(readOnly = true)
    public String originKey(UUID warehouseId) {
        return warehouses.addressPoint(warehouseId).map(p -> p.latitude().setScale(GeoPoint.SCALE,
                        RoundingMode.HALF_UP).toPlainString() + ","
                        + p.longitude().setScale(GeoPoint.SCALE, RoundingMode.HALF_UP).toPlainString())
                .orElse("none");
    }

    private static Distance road(int metres) {
        return new Distance(Status.ROAD, FreightDistancePricing.kilometres(metres), metres);
    }
}
