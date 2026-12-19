package com.stockflow.order.internal.domain;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * One version of a pricing request's route (D5; {@code ordering.pricing_request_route}): the shipping warehouse and the
 * producer of each line, locked by the Production Coordinator. Append-only: a new lock is a new version, never an edit.
 *
 * @param routeChangeRequestId the change applied, for a CHANGE version; null otherwise
 */
public record PricingRoute(UUID id, int routeNo, UUID warehouseId, String productionNote, Cause cause,
                           UUID routeChangeRequestId, UUID lockedBy, Instant lockedAt, List<RouteLine> lines) {

    /** Why the version was written ({@code ck_pricing_request_route_cause}). */
    public enum Cause {
        /** The first lock. */
        INITIAL,
        /** A re-lock before any cost (D14). */
        CORRECTION,
        /** An applied route change request. */
        CHANGE
    }

    /** The producer the version gives one line. */
    public record RouteLine(UUID pricingRequestLineId, UUID producerId) {

        public RouteLine {
            Objects.requireNonNull(pricingRequestLineId, "pricingRequestLineId");
            Objects.requireNonNull(producerId, "producerId");
        }
    }

    public PricingRoute {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(warehouseId, "warehouseId");
        Objects.requireNonNull(cause, "cause");
        Objects.requireNonNull(lockedBy, "lockedBy");
        Objects.requireNonNull(lockedAt, "lockedAt");
        lines = Objects.requireNonNull(lines, "lines").stream()
                .sorted(Comparator.comparing(RouteLine::pricingRequestLineId)).toList();
        if ((cause == Cause.CHANGE) != (routeChangeRequestId != null) || (cause == Cause.INITIAL) != (routeNo == 1)) {
            throw new IllegalArgumentException("route version " + routeNo + " " + cause + " does not fit its cause");
        }
    }

    /** The producer the version gives line {@code lineId}. */
    public Optional<UUID> producerOf(UUID lineId) {
        return lines.stream().filter(l -> l.pricingRequestLineId().equals(lineId)).map(RouteLine::producerId)
                .findFirst();
    }

    /** Line id to producer id. */
    public Map<UUID, UUID> producers() {
        return lines.stream().collect(Collectors.toUnmodifiableMap(RouteLine::pricingRequestLineId,
                RouteLine::producerId));
    }
}
