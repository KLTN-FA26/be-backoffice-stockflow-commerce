package com.stockflow.fulfillment.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * <b>The journey of a trip</b> (kltn-docs 09 §4.5, BR-51, BR-55; XR-4): the milestones its driver taps on the app - or
 * the warehouse manager on the driver's behalf (GT-16) - and what each needs. Pure: built from the trip's status, the
 * milestones it has, and the shipments on its manifest with their status.
 *
 * <pre>
 *   DEPARTED  the trip is out (DISPATCHED, after the handover), once
 *   ARRIVED   after DEPARTED; a shipment on the trip, still without its outcome; once per shipment (no redelivery on
 *             the spot - q2 of P5, 11/12/2026)
 *   RETURNED  "Về kho": after DEPARTED, once no shipment on the trip waits for its outcome (BR-55) - the trip COMPLETED
 *             in the same transaction ({@link DispatchLoad#complete})
 * </pre>
 *
 * <p>A shipment "waits for its outcome" while it is HANDED_OVER - or READY_TO_DISPATCH, the one case where a shipment
 * spread over several vehicles (LP-3) is on a vehicle that left before the last one carrying it did. A milestone tapped
 * again answers {@code TRACKING_MILESTONE_ALREADY_RECORDED} before anything else (the app takes it as recorded and
 * reloads). Stated again in the database: {@code tg_tracking_milestone_journey}, {@code uk_tracking_milestone},
 * {@code uk_tracking_milestone_arrived}, {@code tg_dispatch_load_completed}.</p>
 */
public final class Journey {

    /** The milestones of the journey; PICKED_UP and IN_TRANSIT are those a manager typed before (BR-36), read-only. */
    public enum Milestone {
        DEPARTED, ARRIVED, RETURNED, PICKED_UP, IN_TRANSIT;

        /** A milestone of before: read, never recorded again. */
        public boolean ofBefore() {
            return this == PICKED_UP || this == IN_TRANSIT;
        }

        /**
         * {@code raw}, upper-cased, when it names a milestone that is tapped now (DEPARTED, ARRIVED, RETURNED).
         *
         * @throws BusinessException {@code VALIDATION_FAILED} otherwise - PICKED_UP and IN_TRANSIT included
         */
        public static Milestone tapped(String raw) {
            String name = raw == null ? "" : raw.strip().toUpperCase(Locale.ROOT);
            for (Milestone m : values()) {
                if (!m.ofBefore() && m.name().equals(name)) {
                    return m;
                }
            }
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A milestone is DEPARTED, ARRIVED or RETURNED",
                    List.of(FieldError.of("milestone", "must be DEPARTED, ARRIVED or RETURNED")));
        }
    }

    /** A shipment on the trip's manifest, as it stands. */
    public record Stop(UUID shipmentId, String code, ShipmentStatus status) {

        public Stop {
            Objects.requireNonNull(shipmentId, "shipmentId");
            Objects.requireNonNull(status, "status");
        }

        /** It has no outcome yet: it is with the driver (see the class comment). */
        public boolean awaitsOutcome() {
            return Journey.awaitsOutcome(status);
        }
    }

    private final String loadCode;
    private final LoadStatus status;
    private final boolean departed;
    private final boolean returned;
    private final Set<UUID> arrived;
    private final Map<UUID, Stop> stops = new LinkedHashMap<>();

    /**
     * @param status   the trip's status
     * @param departed whether it has its DEPARTED milestone; {@code returned} its RETURNED one
     * @param arrived  the shipments with an ARRIVED milestone, on this trip or another (once per shipment)
     * @param stops    the shipments on the trip's manifest now
     */
    public Journey(String loadCode, LoadStatus status, boolean departed, boolean returned, Collection<UUID> arrived,
                   Collection<Stop> stops) {
        this.loadCode = Objects.requireNonNull(loadCode, "loadCode");
        this.status = Objects.requireNonNull(status, "status");
        this.departed = departed;
        this.returned = returned;
        this.arrived = arrived == null ? Set.of() : Set.copyOf(arrived);
        if (stops != null) {
            stops.forEach(s -> this.stops.put(s.shipmentId(), s));
        }
    }

    /** A shipment with no outcome yet (see the class comment). */
    public static boolean awaitsOutcome(ShipmentStatus status) {
        return status == ShipmentStatus.HANDED_OVER || status == ShipmentStatus.READY_TO_DISPATCH;
    }

    // ---- what may be tapped now (the app's buttons) ----------------------------------------------------------------

    public boolean canDepart() {
        return status == LoadStatus.DISPATCHED && !departed;
    }

    public boolean canArrive(UUID shipmentId) {
        Stop stop = stops.get(shipmentId);
        return status == LoadStatus.DISPATCHED && departed && stop != null && stop.awaitsOutcome()
                && !arrived.contains(shipmentId);
    }

    public boolean canReturn() {
        return status == LoadStatus.DISPATCHED && departed && !returned && pendingShipmentCodes().isEmpty();
    }

    /** The codes of the shipments on the trip still waiting for their outcome, in code order: what blocks "Về kho". */
    public List<String> pendingShipmentCodes() {
        return stops.values().stream().filter(Stop::awaitsOutcome).map(Stop::code).filter(Objects::nonNull).sorted()
                .toList();
    }

    // ---- the rules ------------------------------------------------------------------------------------------------

    /**
     * What tapping {@code milestone} asks, in the order the app reads the refusals.
     *
     * @param shipmentId ARRIVED only
     * @throws BusinessException {@code TRACKING_MILESTONE_ALREADY_RECORDED}; {@code SHIPMENT_NOT_ON_TRIP};
     *         {@code TRACKING_MILESTONE_LOAD_NOT_DISPATCHED}; {@code TRIP_NOT_DEPARTED}; {@code SHIPMENT_ALREADY_SETTLED};
     *         {@code TRIP_SHIPMENTS_PENDING} ({@code details.shipmentCodes}); {@code VALIDATION_FAILED} (ARRIVED with no
     *         shipment, a milestone of before)
     */
    public void require(Milestone milestone, UUID shipmentId) {
        Objects.requireNonNull(milestone, "milestone");
        if (milestone.ofBefore()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "%s is a milestone of before: read-only"
                    .formatted(milestone), List.of(FieldError.of("milestone", "must be DEPARTED, ARRIVED or RETURNED")));
        }
        switch (milestone) {
            case DEPARTED -> requireDeparture();
            case ARRIVED -> requireArrival(shipmentId);
            case RETURNED -> requireReturn();
            default -> throw new IllegalStateException(milestone.name());
        }
    }

    /** Whether {@code milestone} is already on record (for ARRIVED, of {@code shipmentId}). */
    public boolean recorded(Milestone milestone, UUID shipmentId) {
        return switch (milestone) {
            case DEPARTED -> departed;
            case RETURNED -> returned;
            case ARRIVED -> shipmentId != null && arrived.contains(shipmentId);
            default -> false;
        };
    }

    /**
     * The same tap again is refused first - whatever else changed since, the app takes it as recorded.
     *
     * @throws BusinessException {@code TRACKING_MILESTONE_ALREADY_RECORDED}
     */
    public void requireNotRecorded(Milestone milestone, UUID shipmentId) {
        if (recorded(milestone, shipmentId)) {
            throw new BusinessException(ErrorCode.TRACKING_MILESTONE_ALREADY_RECORDED, (milestone == Milestone.ARRIVED
                    ? "Shipment %s already has its ARRIVED milestone".formatted(codeOf(shipmentId))
                    : "Load %s already has its %s milestone".formatted(loadCode, milestone))
                    + ": a milestone is recorded once");
        }
    }

    private void requireDeparture() {
        requireNotRecorded(Milestone.DEPARTED, null);
        requireOut(Milestone.DEPARTED);
    }

    private void requireArrival(UUID shipmentId) {
        if (shipmentId == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "ARRIVED names the shipment whose delivery point "
                    + "the vehicle reached", List.of(FieldError.of("shipmentId", "must not be null")));
        }
        Stop stop = stops.get(shipmentId);
        if (stop == null) {
            throw new BusinessException(ErrorCode.SHIPMENT_NOT_ON_TRIP, "Shipment %s is not on load %s"
                    .formatted(shipmentId, loadCode));
        }
        requireNotRecorded(Milestone.ARRIVED, shipmentId);
        requireOut(Milestone.ARRIVED);
        requireDeparted(Milestone.ARRIVED);
        if (!stop.awaitsOutcome()) {
            throw new BusinessException(ErrorCode.SHIPMENT_ALREADY_SETTLED, ("Shipment %s is %s: it has its outcome "
                    + "already, so the vehicle arrived there before").formatted(stop.code(), stop.status()));
        }
    }

    private void requireReturn() {
        requireNotRecorded(Milestone.RETURNED, null);
        requireOut(Milestone.RETURNED);
        requireDeparted(Milestone.RETURNED);
        List<String> pending = pendingShipmentCodes();
        if (!pending.isEmpty()) {
            throw new BusinessException(ErrorCode.TRIP_SHIPMENTS_PENDING, ("Load %s comes back once every shipment on it "
                    + "has its outcome; still waiting: %s").formatted(loadCode, String.join(", ", pending)), List.of(),
                    Map.of("shipmentCodes", pending));
        }
    }

    private void requireOut(Milestone milestone) {
        if (status != LoadStatus.DISPATCHED) {
            throw new BusinessException(ErrorCode.TRACKING_MILESTONE_LOAD_NOT_DISPATCHED, ("Load %s is %s: %s is "
                    + "recorded while the vehicle is out on its trip (DISPATCHED)").formatted(loadCode, status,
                    milestone));
        }
    }

    private void requireDeparted(Milestone milestone) {
        if (!departed) {
            throw new BusinessException(ErrorCode.TRIP_NOT_DEPARTED, "Load %s has not departed: %s comes after DEPARTED"
                    .formatted(loadCode, milestone));
        }
    }

    private String codeOf(UUID shipmentId) {
        Stop stop = stops.get(shipmentId);
        return stop == null || stop.code() == null ? String.valueOf(shipmentId) : stop.code();
    }

    public LoadStatus status() { return status; }
    public boolean departed() { return departed; }
    public boolean returned() { return returned; }
    public boolean arrived(UUID shipmentId) { return arrived.contains(shipmentId); }
    public List<Stop> stops() { return List.copyOf(stops.values()); }
}
