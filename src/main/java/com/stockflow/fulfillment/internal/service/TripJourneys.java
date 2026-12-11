package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.logging.LogSafe;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.Journey;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.TrackingMilestoneJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadStore;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.TrackingMilestoneJpaRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Records the journey of a trip (kltn-docs 09 §4.5, BR-51, BR-55; XR-4): a milestone tapped by the trip's driver on the
 * app ({@code DriverTrips}), or by the warehouse manager on the driver's behalf from the load's page (GT-16,
 * {@code Dispatching.recordTrackingMilestone}). One path for both, so the rules cannot drift: {@link Journey} says what
 * each milestone needs; RETURNED ("Về kho") also completes the trip ({@link DispatchLoad#complete}), freeing its vehicle
 * and driver.
 *
 * <p>Lock order: the trip's row only - nothing a milestone writes is locked by anyone holding another lock first (the
 * plan is not touched; a shipment's outcome locks the shipment, never the trip). The tap answers
 * {@code TRACKING_MILESTONE_ALREADY_RECORDED} for a milestone already on record before it compares the version the
 * caller saw, so an app retrying after a lost answer learns the tap was taken. Each milestone moves the trip's version.
 * </p>
 */
@Service
@Transactional
class TripJourneys {

    private static final Logger log = LoggerFactory.getLogger(TripJourneys.class);

    /** Who taps it: the trip's driver, or the warehouse manager on the driver's behalf (with why, GT-16). */
    enum Tapper { DRIVER, ON_BEHALF }

    /** A trip as the tap left it. */
    record Tapped(DispatchLoadJpaEntity header, DispatchLoad load) { }

    private final DispatchLoadJpaRepository loads;
    private final DispatchLoadStore store;
    private final ShipmentJpaRepository shipments;
    private final TrackingMilestoneJpaRepository milestones;
    private final Clock clock;

    TripJourneys(DispatchLoadJpaRepository loads, DispatchLoadStore store, ShipmentJpaRepository shipments,
                 TrackingMilestoneJpaRepository milestones, Clock clock) {
        this.loads = loads;
        this.store = store;
        this.shipments = shipments;
        this.milestones = milestones;
        this.clock = clock;
    }

    /**
     * Taps {@code milestone} on the trip {@code loadId}.
     *
     * @param shipmentId ARRIVED only: the shipment whose delivery point the vehicle reached
     * @param version    the trip's version as the caller saw it
     * @param note       why the warehouse manager taps it for the driver (required then, at most 500 characters);
     *                   ignored for the driver
     * @throws BusinessException {@code LOAD_NOT_FOUND} (also a trip that is not the calling driver's);
     *         {@code OUT_OF_DATA_SCOPE} (on behalf, another warehouse); {@code TRACKING_MILESTONE_ALREADY_RECORDED};
     *         {@code OPTIMISTIC_LOCK}; the refusals of {@link Journey#require}; {@code VALIDATION_FAILED}
     */
    public Tapped tap(UUID loadId, Journey.Milestone milestone, UUID shipmentId, Long version, String note, Tapper tapper,
               CurrentUser actor) {
        boolean onBehalf = tapper == Tapper.ON_BEHALF;
        String why = note == null || note.isBlank() ? null : note.strip();
        if (onBehalf && why == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A milestone entered on the driver's behalf says "
                    + "why (GT-16)", List.of(FieldError.of("note", "must not be blank")));
        }
        if (why != null && why.length() > 500) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The note is at most 500 characters",
                    List.of(FieldError.of("note", "size must be at most 500")));
        }
        DispatchLoadJpaEntity header = lock(loadId, tapper, actor);
        DispatchLoad load = store.load(header);
        Journey journey = journeyOf(load);
        if (milestone != Journey.Milestone.ARRIVED || load.activeShipments().contains(shipmentId)) {
            journey.requireNotRecorded(milestone, shipmentId);
        }
        if (version == null || version != header.getVersion()) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, ("Load %s changed since version %s (now %d): look at "
                    + "the trip again").formatted(load.code(), version, header.getVersion()));
        }
        journey.require(milestone, shipmentId);
        Instant now = clock.instant();
        record(new TrackingMilestoneJpaEntity(Identifiers.newId(), loadId, milestone.name(),
                milestone == Journey.Milestone.ARRIVED ? shipmentId : null, actor.userId(), now, onBehalf,
                onBehalf ? why : null), load.code(), milestone);
        if (milestone == Journey.Milestone.RETURNED) {
            load.complete(actor.userId(), onBehalf, now);
            header = store.save(load, header);
            log.info("Load {} back at its warehouse (COMPLETED){}", load.code(), onBehalf ? " on behalf" : "");
        } else {
            header.touchedAt(now);
            header = loads.saveAndFlush(header);
            log.info("Load {}: {} recorded{}", load.code(), milestone, onBehalf
                    ? " on behalf (" + LogSafe.text(why) + ")" : "");
        }
        return new Tapped(header, load);
    }

    /**
     * A delivery entered on the driver's behalf (GT-16, P5): the milestones it follows, entered with it when missing -
     * DEPARTED (a trip of before, or one the driver never tapped out of the warehouse) and the shipment's ARRIVED -
     * on behalf, with the same note, through the same rules ({@link Journey#require}). The caller holds the trip's
     * row lock; the trip's version is not compared (the record is checked against the shipment's).
     *
     * @return the shipment's ARRIVED milestone, entered now or before
     */
    public TrackingMilestoneJpaEntity enterForDelivery(DispatchLoad load, UUID shipmentId, String note,
                                                       CurrentUser actor) {
        Journey journey = journeyOf(load);
        Instant now = clock.instant();
        if (!journey.departed()) {
            journey.require(Journey.Milestone.DEPARTED, null);
            record(new TrackingMilestoneJpaEntity(Identifiers.newId(), load.id(), Journey.Milestone.DEPARTED.name(),
                    null, actor.userId(), now, true, note), load.code(), Journey.Milestone.DEPARTED);
            journey = journeyOf(load);
        }
        java.util.Optional<TrackingMilestoneJpaEntity> arrived = arrivedMilestone(shipmentId);
        if (arrived.isPresent()) {
            return arrived.get();
        }
        journey.require(Journey.Milestone.ARRIVED, shipmentId);
        TrackingMilestoneJpaEntity row = new TrackingMilestoneJpaEntity(Identifiers.newId(), load.id(),
                Journey.Milestone.ARRIVED.name(), shipmentId, actor.userId(), now, true, note);
        record(row, load.code(), Journey.Milestone.ARRIVED);
        log.info("Load {}: milestones of shipment {} entered on behalf with its delivery ({})", load.code(),
                shipmentId, LogSafe.text(note));
        return row;
    }

    /** The shipment's ARRIVED milestone, on whichever trip (once per shipment). */
    public java.util.Optional<TrackingMilestoneJpaEntity> arrivedMilestone(UUID shipmentId) {
        return milestones.findByShipmentIdInAndMilestone(List.of(shipmentId), Journey.Milestone.ARRIVED.name())
                .stream().findFirst();
    }

    /**
     * The journey of a trip as it stands: its milestones, and the shipments on its manifest with their status. The
     * ARRIVED milestones are read per shipment, on whichever trip (once per shipment).
     */
    @Transactional(readOnly = true)
    public Journey journeyOf(DispatchLoad load) {
        List<UUID> onTrip = load.activeShipments();
        Map<UUID, ShipmentJpaEntity> rows = onTrip.isEmpty() ? Map.of() : shipments.findByIdIn(onTrip).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
        Set<String> kinds = milestones.findByLoadIdOrderByRecordedAtAscIdAsc(load.id()).stream()
                .map(TrackingMilestoneJpaEntity::getMilestone).collect(Collectors.toSet());
        return new Journey(load.code(), load.status(), kinds.contains(Journey.Milestone.DEPARTED.name()),
                kinds.contains(Journey.Milestone.RETURNED.name()), arrivedOf(onTrip),
                onTrip.stream().map(rows::get).filter(java.util.Objects::nonNull)
                        .map(s -> new Journey.Stop(s.getId(), s.getCode(), s.getStatus())).toList());
    }

    /** Of these shipments, those with their ARRIVED milestone. */
    public Set<UUID> arrivedOf(Collection<UUID> shipmentIds) {
        return shipmentIds == null || shipmentIds.isEmpty() ? Set.of()
                : milestones.findByShipmentIdInAndMilestone(shipmentIds, Journey.Milestone.ARRIVED.name()).stream()
                .map(TrackingMilestoneJpaEntity::getShipmentId).collect(Collectors.toSet());
    }

    /**
     * The trip's row lock. The driver reaches only a trip they drive (another's, or none, is {@code LOAD_NOT_FOUND}:
     * nothing says it exists); the warehouse manager only a trip of their warehouses.
     */
    private DispatchLoadJpaEntity lock(UUID loadId, Tapper tapper, CurrentUser actor) {
        if (tapper == Tapper.ON_BEHALF) {
            DispatchLoadJpaRepository.LoadKey key = loads.findKeyById(loadId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
            WarehouseScope.requireWarehouse(key.getWarehouseId());
        }
        DispatchLoadJpaEntity header = loads.lockById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        if (tapper == Tapper.DRIVER && (actor.userId() == null || !actor.userId().equals(header.getDriverUserId())
                || !DriverTrips.VISIBLE.contains(header.getStatus()))) {
            throw new BusinessException(ErrorCode.LOAD_NOT_FOUND);
        }
        return header;
    }

    /**
     * Writes the milestone. Two taps racing past the checks (the same shipment on two vehicles, LP-3) meet the unique
     * indexes: the same 409 the check gives.
     */
    private void record(TrackingMilestoneJpaEntity row, String loadCode, Journey.Milestone milestone) {
        try {
            milestones.saveAndFlush(row);
        } catch (org.springframework.dao.DataIntegrityViolationException raced) {
            String message = raced.getMostSpecificCause().getMessage();
            if (message != null && message.contains("uk_tracking_milestone")) {
                throw new BusinessException(ErrorCode.TRACKING_MILESTONE_ALREADY_RECORDED, ("Load %s: %s was recorded "
                        + "meanwhile").formatted(loadCode, milestone));
            }
            throw raced;
        }
    }
}
