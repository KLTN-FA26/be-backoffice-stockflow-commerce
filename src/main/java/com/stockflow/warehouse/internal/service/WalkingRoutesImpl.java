package com.stockflow.warehouse.internal.service;

import com.stockflow.warehouse.api.PutawayTripView;
import com.stockflow.warehouse.api.WalkingRoutes;
import com.stockflow.warehouse.internal.domain.PutawayRoute;
import com.stockflow.warehouse.internal.repository.PutawayStopReader;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** The only implementation of {@link WalkingRoutes}: location codes turned into ids, then {@link RouteBuilder}. */
@Service
@Transactional(readOnly = true)
class WalkingRoutesImpl implements WalkingRoutes {

    private final PutawayStopReader stopReader;
    private final RouteBuilder routes;

    WalkingRoutesImpl(PutawayStopReader stopReader, RouteBuilder routes) {
        this.stopReader = stopReader;
        this.routes = routes;
    }

    @Override
    public Map<String, PutawayTripView.MapPoint> standPoints(Collection<String> locationCodes) {
        Map<String, PutawayTripView.MapPoint> points = new HashMap<>();
        Map<String, UUID> ids = stopReader.idsOf(locationCodes);
        stopReader.stopsOf(ids.values()).values().stream().filter(stop -> stop.point() != null)
                .forEach(stop -> points.put(stop.locationCode(),
                        new PutawayTripView.MapPoint(stop.point().x(), stop.point().y())));
        return points;
    }

    @Override
    public Distances distances(UUID warehouseId, Collection<String> locationCodes) {
        Map<String, PutawayTripView.MapPoint> stand = standPoints(locationCodes);
        Map<String, PutawayRoute.Point> points = new HashMap<>();
        stand.forEach((code, p) -> points.put(code, new PutawayRoute.Point(
                p.x(), p.y())));
        PutawayRoute.Metric metric = routes.metricOf(warehouseId);
        Map<String, java.util.function.ToDoubleFunction<PutawayRoute.Point>>
                from = new HashMap<>();
        return (fromCode, toCode) -> {
            var a = points.get(fromCode);
            var b = points.get(toCode);
            if (a == null || b == null) {
                return Double.POSITIVE_INFINITY;
            }
            return from.computeIfAbsent(fromCode, code -> metric.from(a)).applyAsDouble(b);
        };
    }

    @Override
    public List<Stop> route(UUID warehouseId, String originLocationCode, Collection<String> locationCodes) {
        Set<String> wanted = new LinkedHashSet<>(locationCodes);
        wanted.remove(null);
        Set<String> lookup = new LinkedHashSet<>(wanted);
        if (originLocationCode != null) {
            lookup.add(originLocationCode);
        }
        Map<String, UUID> ids = stopReader.idsOf(lookup);
        Map<UUID, String> codes = new HashMap<>();
        ids.forEach((code, id) -> codes.put(id, code));
        Set<UUID> known = new LinkedHashSet<>();
        wanted.stream().map(ids::get).filter(Objects::nonNull).forEach(known::add);
        RouteBuilder.Route route = routes.route(warehouseId, known,
                Collections.singletonList(ids.get(originLocationCode)));
        List<List<PutawayTripView.MapPoint>> paths = routes.paths(route);
        List<Stop> stops = new ArrayList<>();
        for (int i = 0; i < route.stops().size(); i++) {
            PutawayRoute.Stop stop = route.stops().get(i);
            stops.add(new Stop(i + 1, codes.get(stop.locationId()), stop.point() == null ? null : stop.point().x(),
                    stop.point() == null ? null : stop.point().y(), paths.get(i)));
        }
        // A code with no location at all: still listed, last, so a picker is never told a line does not exist.
        wanted.stream().filter(code -> !ids.containsKey(code)).sorted()
                .forEach(code -> stops.add(new Stop(stops.size() + 1, code, null, null, null)));
        return stops;
    }
}
