package com.stockflow.customer.internal.service;

import com.stockflow.common.domain.GeoPoint;
import com.stockflow.customer.api.RoadDistances;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.OptionalInt;

/**
 * {@link RoadDistances} by Goong's distance matrix (pricing plan 2026-12-03 section 2.2), with the address suggestions'
 * key and client: no key, no call. Every failure answers empty and is logged as a warning without the URL (it carries the
 * key), so an outage shows in the log but never on a quote.
 */
@Service
class GoongRoadDistances implements RoadDistances {

    private static final Logger log = LoggerFactory.getLogger(GoongRoadDistances.class);

    private final GoongClient goong;
    private final GoongProperties properties;

    GoongRoadDistances(GoongClient goong, GoongProperties properties) {
        this.goong = goong;
        this.properties = properties;
    }

    @Override
    public OptionalInt metres(GeoPoint from, GeoPoint to) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        if (!properties.enabled()) {
            return OptionalInt.empty();
        }
        try {
            int metres = goong.roadMetres(from.latitude(), from.longitude(), to.latitude(), to.longitude());
            return metres < 0 ? OptionalInt.empty() : OptionalInt.of(metres);
        } catch (GoongClient.GoongUnavailable unavailable) {
            log.warn("Goong distance matrix unavailable: {}", unavailable.getMessage());
            return OptionalInt.empty();
        }
    }
}
