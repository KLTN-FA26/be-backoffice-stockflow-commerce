package com.stockflow.warehouse.internal.service;

import com.stockflow.warehouse.api.PutawayTripView;
import com.stockflow.warehouse.internal.domain.PutawayRoute;
import com.stockflow.warehouse.internal.domain.WalkingPath;
import com.stockflow.warehouse.internal.repository.PutawayStopReader;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Orders stops on the map and draws the line to each: one logic for the putaway trip and the pick route, so a clerk
 * and a picker are walked the same way (issue #410). Reads only; the caller's transaction, if any, is joined.
 */
@Component
class RouteBuilder {

    private final PutawayStopReader stopReader;

    RouteBuilder(PutawayStopReader stopReader) {
        this.stopReader = stopReader;
    }

    /**
     * The stops in visiting order, and the point they were ordered from.
     *
     * @param origin the origin the map could place, or null: then the stops are ordered by code from the first
     * @param map    the warehouse's walking map the stops were ordered by, kept to draw the lines; empty when it has none
     */
    record Route(PutawayRoute.Stop origin, List<PutawayRoute.Stop> stops, Optional<WalkingPath> map) {
    }

    /**
     * @param origins where the route may start, best first (nulls allowed): the first one the map can place is used;
     *                with none, the route begins at the first stop by code
     */
    Route route(UUID warehouseId, Set<UUID> locationIds, List<UUID> origins) {
        locationIds.remove(null);
        Set<UUID> wanted = new LinkedHashSet<>(locationIds);
        origins.stream().filter(Objects::nonNull).forEach(wanted::add);
        Map<UUID, PutawayRoute.Stop> known = stopReader.stopsOf(wanted);
        PutawayRoute.Stop origin = origins.stream().filter(Objects::nonNull).map(known::get)
                .filter(stop -> stop != null && stop.point() != null).findFirst().orElse(null);
        List<PutawayRoute.Stop> stops = new ArrayList<>();
        for (UUID location : locationIds) {
            // A location the map does not know still gets a stop: after every one it can place.
            stops.add(known.getOrDefault(location, new PutawayRoute.Stop(location, location.toString(), null, false)));
        }
        Optional<WalkingPath> map = stopReader.walkingMapOf(warehouseId);
        return new Route(origin, PutawayRoute.order(origin == null ? null : origin.point(), stops, metricOf(map)),
                map);
    }

    /** The walk round the warehouse's map; Manhattan when it has none. */
    PutawayRoute.Metric metricOf(UUID warehouseId) {
        return metricOf(stopReader.walkingMapOf(warehouseId));
    }

    private static PutawayRoute.Metric metricOf(Optional<WalkingPath> map) {
        return map.<PutawayRoute.Metric>map(walking -> walking::distancesFrom).orElse(PutawayRoute.Metric.MANHATTAN);
    }

    /** The line to walk to each stop, in the stops' order; null where none can be drawn. */
    List<List<PutawayTripView.MapPoint>> paths(Route route) {
        List<List<PutawayTripView.MapPoint>> paths = new ArrayList<>();
        if (route.stops().isEmpty()) {
            return paths;
        }
        Optional<WalkingPath> map = route.map();
        if (map.isEmpty()) {
            route.stops().forEach(stop -> paths.add(null));
            return paths;
        }
        List<PutawayRoute.Point> points = route.stops().stream().map(PutawayRoute.Stop::point).toList();
        for (Optional<List<PutawayRoute.Point>> leg : map.get().legs(
                route.origin() == null ? null : route.origin().point(), points)) {
            paths.add(leg.map(line -> line.stream().map(p -> new PutawayTripView.MapPoint(p.x(), p.y())).toList())
                    .orElse(null));
        }
        return paths;
    }
}
