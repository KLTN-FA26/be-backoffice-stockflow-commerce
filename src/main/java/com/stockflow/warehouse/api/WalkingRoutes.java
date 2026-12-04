package com.stockflow.warehouse.api;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Where locations stand on the warehouse map, and the walk between them - the putaway trip's route (issue #410)
 * offered to the modules that send people to bins: fulfillment's pick route, inventory's choice between cartons of
 * the same receipt day. Reads only, nothing is stored; a location the map cannot place is answered, never refused.
 */
public interface WalkingRoutes {

    /** Where a person stands to reach each location; a code the map cannot place is absent. */
    Map<String, PutawayTripView.MapPoint> standPoints(Collection<String> locationCodes);

    /**
     * The locations in visiting order: nearest first - by the walk round shelves and walls, Manhattan on a warehouse
     * with no map - from {@code originLocationCode}, then from each stop
     * in turn; with no origin the map can place, from the first location by code. A location the map cannot place
     * comes last, with no point and no path.
     *
     * @param originLocationCode where the person is now; null when unknown
     */
    List<Stop> route(UUID warehouseId, String originLocationCode, Collection<String> locationCodes);

    /**
     * How far a person walks between the locations among {@code locationCodes}, round shelves, walls and closed doors as
     * the route does - Manhattan on a warehouse with no map. The map is read once here; each origin asked for is
     * searched once and remembered, so the answer is cheap to ask again and again. Not thread-safe: one per call.
     */
    Distances distances(UUID warehouseId, Collection<String> locationCodes);

    /** Walking distances between known locations, in metres. */
    @FunctionalInterface
    interface Distances {

        /**
         * From one location to another: 0 from a location the map places to itself; {@link Double#POSITIVE_INFINITY}
         * when either cannot be placed (or was not among the codes asked for) or no way leads there.
         */
        double between(String fromLocationCode, String toLocationCode);
    }

    /**
     * @param path the line to walk to it round shelves, walls and closed doors, from the origin for the first stop;
     *             null when it cannot be drawn
     */
    record Stop(int sequence, String locationCode, BigDecimal x, BigDecimal y, List<PutawayTripView.MapPoint> path) {
        public Stop {
            path = path == null ? null : List.copyOf(path);
        }
    }
}
