package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.fulfillment.internal.domain.DeliveryRecording;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentCartonOutcomeJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.TransportIncidentJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadStore;
import com.stockflow.fulfillment.internal.repository.ShipmentCartonOutcomeJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.TransportIncidentJpaRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The warehouse manager corrects a transport incident (kltn-docs 09 §4.3 steps 9-10, BR-53; delivery round P6):
 * cancels one recorded by mistake, with a reason, or replaces its list of cartons. Never so that a carton missing or
 * refused WET / TORN / CRUSHED, in force on the trip, is left in no standing incident ({@code
 * DELIVERY_INCIDENT_REQUIRED}); the database says the same at commit ({@code tg_transport_incident_coverage}). An
 * incident is never deleted, and a cancelled one is not changed again.
 *
 * <p>Under the trip's row lock, the lock a delivery recorded on it and a correction of one of its shipments' results
 * read the trip's incidents under.</p>
 */
@Service
@Transactional
public class IncidentCorrections {

    private static final Logger log = LoggerFactory.getLogger(IncidentCorrections.class);

    private final DispatchLoadJpaRepository loads;
    private final DispatchLoadStore store;
    private final TransportIncidentJpaRepository incidents;
    private final ShipmentJpaRepository shipments;
    private final ShipmentCartonOutcomeJpaRepository cartonOutcomes;
    private final DeliveryRecords deliveries;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    IncidentCorrections(DispatchLoadJpaRepository loads, DispatchLoadStore store,
                        TransportIncidentJpaRepository incidents, ShipmentJpaRepository shipments,
                        ShipmentCartonOutcomeJpaRepository cartonOutcomes, DeliveryRecords deliveries, Clock clock) {
        this.loads = loads;
        this.store = store;
        this.incidents = incidents;
        this.shipments = shipments;
        this.cartonOutcomes = cartonOutcomes;
        this.deliveries = deliveries;
        this.clock = clock;
    }

    /**
     * Cancels the incident with a reason (at most 500 characters), once.
     *
     * @throws BusinessException {@code LOAD_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE}; {@code NOT_FOUND};
     *         {@code VALIDATION_FAILED}; {@code CONFLICT} for one cancelled already; {@code DELIVERY_INCIDENT_REQUIRED}
     *         ({@code details.packageIds}) when a missing or damaged carton would be left in no standing incident
     */
    public void cancel(UUID loadId, UUID incidentId, String reason, CurrentUser actor) {
        String why = reason == null || reason.isBlank() ? null : reason.strip();
        if (why == null || why.length() > 500) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A cancelled incident says why",
                    List.of(FieldError.of("reason", "required, at most 500 characters")));
        }
        DispatchLoadJpaEntity header = lockTrip(loadId);
        TransportIncidentJpaEntity incident = standing(loadId, incidentId);
        requireCovered(loadId, incidentId, Set.of());
        Instant now = clock.instant();
        incident.cancel(why, actor.userId(), now);
        incidents.saveAndFlush(incident);
        header.touchedAt(now);
        loads.saveAndFlush(header);
        log.info("Load {}: transport incident {} cancelled ({})", header.getCode(), incidentId, why);
    }

    /**
     * Replaces the incident's cartons: at least one, each a carton of the trip (of the incident's shipment when it names
     * one).
     *
     * @throws BusinessException as {@link #cancel}; {@code DELIVERY_CARTONS_INCOMPLETE}
     *         ({@code details.unknownPackageIds}) for a carton not of the trip
     */
    public void replacePackages(UUID loadId, UUID incidentId, List<UUID> packageIds, CurrentUser actor) {
        Set<UUID> wanted = packageIds == null ? Set.of() : new LinkedHashSet<>(packageIds);
        if (wanted.isEmpty() || wanted.contains(null)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "An incident names at least one carton",
                    List.of(FieldError.of("packageIds", "at least one carton")));
        }
        DispatchLoadJpaEntity header = lockTrip(loadId);
        TransportIncidentJpaEntity incident = standing(loadId, incidentId);
        DispatchLoad load = store.load(header);
        Collection<UUID> onTrip = incident.getShipmentId() == null ? load.activeShipments()
                : List.of(incident.getShipmentId());
        Set<UUID> cartons = deliveries.cartonsOnVehicle(header, onTrip).values().stream().flatMap(List::stream)
                .map(PackageJpaEntity::getId).collect(Collectors.toSet());
        List<String> unknown = wanted.stream().filter(id -> !cartons.contains(id)).map(UUID::toString).toList();
        if (!unknown.isEmpty()) {
            throw new BusinessException(ErrorCode.DELIVERY_CARTONS_INCOMPLETE, "Cartons %s are not on this trip"
                    .formatted(unknown), List.of(), Map.<String, Object>of("missingPackageIds", List.of(),
                    "unknownPackageIds", unknown));
        }
        requireCovered(loadId, incidentId, wanted);
        incidents.removePackagesExcept(incidentId, wanted);
        wanted.forEach(id -> incidents.addPackage(incidentId, id));
        Instant now = clock.instant();
        header.touchedAt(now);
        loads.saveAndFlush(header);
        log.info("Load {}: transport incident {} now names {} carton(s)", header.getCode(), incidentId,
                wanted.size());
    }

    /**
     * BR-53 once the incident names only {@code kept} (nothing, cancelled): every carton in force on the trip that is
     * missing or refused for damage is still in a standing incident.
     */
    private void requireCovered(UUID loadId, UUID incidentId, Set<UUID> kept) {
        Set<UUID> covered = new HashSet<>(kept);
        incidents.findByLoadIdOrderByRecordedAtAscIdAsc(loadId).stream()
                .filter(i -> i.getCancelledAt() == null && !i.getId().equals(incidentId))
                .forEach(i -> covered.addAll(i.getPackageIds()));
        List<UUID> onTrip = shipments.findByLoadId(loadId).stream().map(ShipmentJpaEntity::getId).toList();
        if (onTrip.isEmpty()) {
            return;
        }
        List<String> uncovered = cartonOutcomes.findByShipmentIdInAndSupersededAtIsNull(onTrip).stream()
                .filter(IncidentCorrections::needsIncident).map(ShipmentCartonOutcomeJpaEntity::getPackageId)
                .filter(id -> !covered.contains(id)).map(UUID::toString).sorted().toList();
        if (!uncovered.isEmpty()) {
            throw new BusinessException(ErrorCode.DELIVERY_INCIDENT_REQUIRED, ("Missing or damaged cartons %s would be in "
                    + "no transport incident (09 BR-53)").formatted(uncovered), List.of(),
                    Map.<String, Object>of("packageIds", uncovered));
        }
    }

    private static boolean needsIncident(ShipmentCartonOutcomeJpaEntity row) {
        return new DeliveryRecording.Carton(row.getPackageId(), DeliveryRecording.cartonOutcome(row.getOutcome()),
                DeliveryRecording.refusalReason(row.getRefusalReason()), List.of(), null).needsIncident();
    }

    private TransportIncidentJpaEntity standing(UUID loadId, UUID incidentId) {
        TransportIncidentJpaEntity incident = incidents.findById(incidentId)
                .filter(i -> i.getLoadId().equals(loadId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No incident " + incidentId));
        if (incident.getCancelledAt() != null) {
            throw new BusinessException(ErrorCode.CONFLICT, "Incident %s was cancelled on %s: it stays as it was"
                    .formatted(incidentId, incident.getCancelledAt()));
        }
        return incident;
    }

    private DispatchLoadJpaEntity lockTrip(UUID loadId) {
        DispatchLoadJpaRepository.LoadKey key = loads.findKeyById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(key.getWarehouseId());
        return Objects.requireNonNull(loads.lockById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND)));
    }
}
