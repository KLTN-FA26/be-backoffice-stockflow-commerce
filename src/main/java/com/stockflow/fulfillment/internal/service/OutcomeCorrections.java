package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.PreparedFiles;
import com.stockflow.common.storage.StagedUploads;
import com.stockflow.common.storage.StoredFile;
import com.stockflow.fulfillment.internal.domain.DeliveryRecording;
import com.stockflow.fulfillment.internal.domain.OutcomeCorrection;
import com.stockflow.fulfillment.internal.domain.Shipment;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.entity.DeliveryOutcomeCorrectionFileJpaEntity;
import com.stockflow.fulfillment.internal.entity.DeliveryOutcomeCorrectionJpaEntity;
import com.stockflow.fulfillment.internal.entity.DeliveryPhotoJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentCartonOutcomeJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentPodFileJpaEntity;
import com.stockflow.fulfillment.internal.entity.TransportIncidentJpaEntity;
import com.stockflow.fulfillment.internal.repository.DeliveryOutcomeCorrectionFileJpaRepository;
import com.stockflow.fulfillment.internal.repository.DeliveryOutcomeCorrectionJpaRepository;
import com.stockflow.fulfillment.internal.repository.DeliveryPhotoJpaRepository;
import com.stockflow.fulfillment.internal.repository.DeliveryRecordJpaRepository;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentCartonOutcomeJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentLocks;
import com.stockflow.fulfillment.internal.repository.ShipmentPodFileJpaRepository;
import com.stockflow.fulfillment.internal.repository.TransportIncidentJpaRepository;
import com.stockflow.inventory.api.CartonReturns;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderShipmentStatus;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.ShipmentExceptions;
import com.stockflow.order.api.ShipmentOutcomeCorrection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * <b>The warehouse manager corrects a delivery result</b> - the whole shipment and carton by carton (kltn-docs 09 §4.3
 * step 10, §5.1; E17; delivery round P6, owner decisions impl-giao-p6-q1, q2). {@link OutcomeCorrection} holds the
 * rules - the new result has the shape a driver's record of it would have ({@link DeliveryRecording}) - and this class
 * reads what they are checked against and writes what they allow.
 *
 * <p>The driver's {@code delivery_record} never changes (BR-50). A correction is a {@code delivery_outcome_correction}
 * row; when the cartons change, the rows in force are superseded and a new set naming the correction is written. The
 * result in force is the shipment's status with its carton rows not superseded.</p>
 *
 * <p>As every attachment of this codebase, and as {@link DeliveryRecords}: the files (the evidence - uploads of kind
 * POD when the new result has cartons received, FAILURE_EVIDENCE otherwise, or of no kind; REFUSAL photos; INCIDENT
 * photos) are checked, scanned and stored with no transaction held, then everything is written in ONE short
 * transaction and the files adopted only if it commits. A request sent again after it committed is answered with the
 * shipment as it is (its first upload is found kept).</p>
 *
 * <p>Lock order: the shipment's row, then (through {@code OrderService}) the order's - the handover's order. Write order
 * (foreign keys, and the database's checks): the correction (it checks the shipment is still what it corrects), the
 * rows superseded, the new carton rows, incidents, photos and files, then the shipment; the database checks the whole
 * at commit ({@code tg_delivery_outcome_correction_complete}, {@code tg_delivery_outcome_correction_proof}).</p>
 */
@Service
@Transactional(readOnly = true)
public class OutcomeCorrections {

    private static final Logger log = LoggerFactory.getLogger(OutcomeCorrections.class);

    /**
     * A correction as asked (contract P6 {@code OutcomeCorrectionRequest}).
     *
     * @param version the shipment's version
     */
    public record Correction(String outcome, Long version, String reason, List<UUID> evidenceUploadIds,
                             String reservation, String failureReason, String failureNote,
                             List<DeliveryRecording.Carton> cartons, List<DeliveryRecording.Incident> incidents) {

        public Correction {
            evidenceUploadIds = evidenceUploadIds == null ? List.of() : List.copyOf(evidenceUploadIds);
            cartons = cartons == null ? List.of() : List.copyOf(cartons);
            incidents = incidents == null ? List.of() : List.copyOf(incidents);
        }
    }

    private final Shipments shipments;
    private final ShipmentJpaRepository shipmentRows;
    private final ShipmentLocks locks;
    private final DeliveryRecords deliveries;
    private final DeliveryRecordJpaRepository records;
    private final PackageJpaRepository packages;
    private final ShipmentCartonOutcomeJpaRepository cartonOutcomes;
    private final DeliveryOutcomeCorrectionJpaRepository corrections;
    private final DeliveryOutcomeCorrectionFileJpaRepository correctionFiles;
    private final ShipmentPodFileJpaRepository proofs;
    private final DeliveryPhotoJpaRepository photos;
    private final TransportIncidentJpaRepository incidents;
    private final ShipmentTimeline timeline;
    private final OrderService orders;
    private final CartonReturns cartonReturns;
    private final StagedUploads staged;
    private final TransactionOperations tx;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    OutcomeCorrections(Shipments shipments, ShipmentJpaRepository shipmentRows, ShipmentLocks locks,
                       DeliveryRecords deliveries, DeliveryRecordJpaRepository records, PackageJpaRepository packages,
                       ShipmentCartonOutcomeJpaRepository cartonOutcomes,
                       DeliveryOutcomeCorrectionJpaRepository corrections,
                       DeliveryOutcomeCorrectionFileJpaRepository correctionFiles, ShipmentPodFileJpaRepository proofs,
                       DeliveryPhotoJpaRepository photos, TransportIncidentJpaRepository incidents,
                       ShipmentTimeline timeline, OrderService orders, CartonReturns cartonReturns,
                       StagedUploads staged, TransactionOperations tx, Clock clock) {
        this.shipments = shipments;
        this.shipmentRows = shipmentRows;
        this.locks = locks;
        this.deliveries = deliveries;
        this.records = records;
        this.packages = packages;
        this.cartonOutcomes = cartonOutcomes;
        this.corrections = corrections;
        this.correctionFiles = correctionFiles;
        this.proofs = proofs;
        this.photos = photos;
        this.incidents = incidents;
        this.timeline = timeline;
        this.orders = orders;
        this.cartonReturns = cartonReturns;
        this.staged = staged;
        this.tx = tx;
        this.clock = clock;
    }

    /**
     * Corrects the delivery result of {@code shipmentId} (a shipment of the caller's warehouses, at its version).
     *
     * @throws BusinessException {@code SHIPMENT_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE}; {@code OPTIMISTIC_LOCK};
     *         {@code DELIVERY_CORRECTION_NOT_ALLOWED}; {@code DELIVERY_CORRECTION_ORDER_COMPLETED};
     *         {@code DELIVERY_CORRECTION_NOTHING_CHANGED}; {@code DELIVERY_CORRECTION_RETURNED_CARTON}; the refusals of
     *         {@link DeliveryRecording} ({@code DELIVERY_CARTONS_INCOMPLETE}, {@code DELIVERY_EXCEPTION_SHAPE},
     *         {@code DELIVERY_INCIDENT_REQUIRED}, {@code DELIVERY_FILES_INVALID}, {@code DELIVERY_REASON_RETIRED},
     *         {@code VALIDATION_FAILED}); the order's ({@code ORDER_DELIVERY_HAS_RETURN},
     *         {@code ORDER_DELIVERY_NOT_CORRECTABLE})
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Shipments.ShipmentDetail correct(UUID shipmentId, Correction correction, CurrentUser actor) {
        Objects.requireNonNull(correction, "correction");
        ShipmentStatus target = OutcomeCorrection.outcome(correction.outcome());
        OutcomeCorrection.Request request = new OutcomeCorrection.Request(target, correction.reason(),
                correction.evidenceUploadIds(), correction.reservation(),
                DeliveryRecording.failureReason(correction.failureReason()), correction.failureNote(),
                correction.cartons(), correction.incidents());
        Map<UUID, DeliveryRecords.UploadKind> kinds = kindsOf(request);
        List<UUID> uploads = new ArrayList<>(kinds.keySet());
        if (uploads.isEmpty()) {
            throw DeliveryRecords.filesInvalid("a correction takes 1 to 5 files proving it (09 BR-28)");
        }
        if (kept(shipmentId, uploads.getFirst(), actor.userId())) {
            return tx.execute(status -> shipments.get(shipmentId));
        }
        try (PreparedFiles prepared = deliveries.prepare(uploads, kinds, actor.userId())) {
            Map<UUID, StoredFile> files = new HashMap<>();
            for (int i = 0; i < uploads.size(); i++) {
                files.put(uploads.get(i), prepared.files().get(i).file());
            }
            return tx.execute(status -> {
                Shipments.ShipmentDetail detail = write(shipmentId, correction.version(), request, files, actor);
                prepared.adopt();
                return detail;
            });
        }
    }

    private Shipments.ShipmentDetail write(UUID shipmentId, Long version, OutcomeCorrection.Request request,
                                           Map<UUID, StoredFile> files, CurrentUser actor) {
        ShipmentJpaEntity row = locks.lock(Set.of(shipmentId)).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.SHIPMENT_NOT_FOUND));
        WarehouseScope.requireWarehouse(row.getWarehouseId());
        if (!Objects.equals(version, row.getVersion())) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, ("Shipment %s changed since version %s (now %d): "
                    + "look at it again").formatted(row.getCode(), version, row.getVersion()));
        }
        OrderSummary order = orders.findById(row.getOrderId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + row.getOrderId()));
        if (row.isWholeOrderHandover() || order.lifecycle() == null || order.lifecycle().shipments().stream()
                .noneMatch(s -> s.shipmentId().equals(row.getId()))) {
            throw new BusinessException(ErrorCode.DELIVERY_CORRECTION_NOT_ALLOWED, ("Shipment %s left as the whole "
                    + "order before shipments were recorded: its result is the order's, not corrected here")
                    .formatted(row.getCode()));
        }
        DispatchLoadJpaEntity trip = deliveries.tripOf(row);
        List<PackageJpaEntity> onVehicle = trip == null
                ? packages.findByShipmentIdOrderByPackageNoAsc(shipmentId).stream().filter(p -> p.getStatus().ships())
                        .toList()
                : deliveries.cartonsOnVehicle(trip, List.of(shipmentId)).getOrDefault(shipmentId, List.of());
        Set<UUID> vehicle = onVehicle.stream().map(PackageJpaEntity::getId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        List<ShipmentCartonOutcomeJpaEntity> inForce = cartonOutcomes.findByShipmentIdInAndSupersededAtIsNull(
                List.of(shipmentId));
        OutcomeCorrection.Current current = new OutcomeCorrection.Current(row.getStatus(), statesOf(inForce),
                order.status() != OrderStatus.COMPLETED && order.status() != OrderStatus.CLOSED);
        Set<UUID> standing = row.getLoadId() == null ? Set.of() : deliveries.standingIncidentCartons(row.getLoadId());
        OutcomeCorrection.Checked checked = OutcomeCorrection.check(request, current, vehicle, standing,
                backInWarehouse(onVehicle));
        if (!request.incidents().isEmpty() && row.getLoadId() == null) {
            throw new BusinessException(ErrorCode.SHIPMENT_NOT_ON_TRIP, ("Shipment %s left on no trip: a transport "
                    + "incident is of a trip").formatted(row.getCode()));
        }

        Instant now = clock.instant();
        UUID by = actor.userId();
        ShipmentStatus before = row.getStatus();
        ShipmentStatus target = request.outcome();
        Shipment shipment = row.toDomain();
        // A failure corrected to a delivery stands for the delivery the driver came for (q2 of P5: no redelivery on
        // the spot) - the one a correction to a failure undid, else the driver's record - never the moment of this
        // correction, which would date the invoice on a day the goods did not change hands (audit r3 EINV-1).
        Instant at = before == ShipmentStatus.DELIVERY_FAILED && target != ShipmentStatus.DELIVERY_FAILED
                ? deliveryRestored(row) : target == ShipmentStatus.DELIVERY_FAILED ? now : shipment.snapshot().outcomeAt();
        if (at == null) {
            at = now;
        }
        Instant undone = target == ShipmentStatus.DELIVERY_FAILED && before != ShipmentStatus.DELIVERY_FAILED
                ? shipment.snapshot().outcomeAt() : null;
        if (undone != null && undone.isAfter(now)) {
            undone = now;
        }

        UUID correctionId = Identifiers.newId();
        corrections.saveAndFlush(new DeliveryOutcomeCorrectionJpaEntity(correctionId, shipmentId, before.name(),
                target.name(), request.failureReason() == null ? null : request.failureReason().name(),
                request.failureNote(), request.reason(), by, now, undone, checked.cartonsChanged(),
                checked.receivedBefore(), checked.receivedAfter()));

        Map<UUID, UUID> outcomeIdOf = new HashMap<>();
        if (checked.cartonsChanged()) {
            inForce.forEach(c -> c.supersede(now));
            cartonOutcomes.saveAllAndFlush(inForce);
            List<ShipmentCartonOutcomeJpaEntity> rows = new ArrayList<>();
            for (DeliveryRecording.Carton c : request.cartons()) {
                UUID id = Identifiers.newId();
                outcomeIdOf.put(c.packageId(), id);
                rows.add(ShipmentCartonOutcomeJpaEntity.ofCorrection(id, shipmentId, c.packageId(), correctionId,
                        c.outcome().name(), c.refusalReason() == null ? null : c.refusalReason().name(), c.note(), by,
                        now));
            }
            cartonOutcomes.saveAllAndFlush(rows);
        }
        Map<UUID, DeliveryRecording.Incident> incidentOf = new LinkedHashMap<>();
        List<TransportIncidentJpaEntity> incidentRows = new ArrayList<>();
        for (DeliveryRecording.Incident incident : request.incidents()) {
            TransportIncidentJpaEntity made = new TransportIncidentJpaEntity(Identifiers.newId(), row.getLoadId(),
                    trip == null ? null : trip.getVehicleId(), trip == null ? null : trip.getDriverUserId(), shipmentId,
                    null, incident.type().name(), incident.cause(), new LinkedHashSet<>(incident.packageIds()), by,
                    now, true);
            incidentRows.add(made);
            incidentOf.put(made.getId(), incident);
        }
        incidents.saveAllAndFlush(incidentRows);

        List<DeliveryPhotoJpaEntity> photoRows = new ArrayList<>();
        request.cartons().forEach(c -> c.photoUploadIds().forEach(u -> photoRows.add(DeliveryRecords.photo(
                DeliveryPhotoJpaEntity.Kind.REFUSAL, outcomeIdOf.get(c.packageId()), files.get(u), by, now))));
        incidentOf.forEach((id, incident) -> incident.photoUploadIds().forEach(u -> photoRows.add(
                DeliveryRecords.photo(DeliveryPhotoJpaEntity.Kind.INCIDENT, id, files.get(u), by, now))));
        photos.saveAllAndFlush(photoRows);
        if (target == ShipmentStatus.DELIVERY_FAILED) {
            correctionFiles.saveAllAndFlush(request.evidenceUploadIds().stream().map(u -> {
                StoredFile f = files.get(u);
                return new DeliveryOutcomeCorrectionFileJpaEntity(Identifiers.newId(), correctionId, f.key(),
                        f.originalName(), f.contentType(), f.sizeBytes(), by, now);
            }).toList());
        } else {
            proofs.saveAllAndFlush(request.evidenceUploadIds().stream().map(u -> {
                StoredFile f = files.get(u);
                return new ShipmentPodFileJpaEntity(Identifiers.newId(), shipmentId, f.key(), f.originalName(),
                        f.contentType(), f.sizeBytes(), by, now, correctionId);
            }).toList());
        }

        shipment.correctResult(target, request.failureReason(), request.failureNote(), by, at);
        OrderSummary followed = orders.correctShipmentOutcome(new ShipmentOutcomeCorrection(row.getOrderId(),
                shipmentId, OrderShipmentStatus.valueOf(target.name()),
                target == ShipmentStatus.DELIVERED_WITH_EXCEPTIONS ? receivedByLine(request.cartons(), onVehicle)
                        : Map.of(),
                target == ShipmentStatus.DELIVERED_WITH_EXCEPTIONS ? checked.receivedAfter() : 0,
                request.failureReason() == null ? null
                        : com.stockflow.order.api.DeliveryFailureReason.valueOf(request.failureReason().name()),
                request.failureNote(), target == ShipmentStatus.DELIVERY_FAILED ? null : shipment.snapshot().outcomeAt(),
                shipment.deliveredOn(), correctionId, now, by));
        row.apply(shipment);
        shipmentRows.saveAndFlush(row);
        timeline.record(shipment, before, followed, null, trip == null ? null : trip.getCode());
        log.info("Shipment {}: {} corrected to {} by hand ({} -> {} carton(s) received{})", row.getCode(), before,
                target, checked.receivedBefore(), checked.receivedAfter(),
                checked.cartonsChanged() ? ", cartons rewritten" : "");
        return shipments.get(shipmentId);
    }

    /**
     * The delivery a failure corrected to a delivery stands for: the one the shipment's latest correction - a delivery
     * corrected to a failure - undid; else the driver's visit (the record of the failure); null for neither.
     */
    private Instant deliveryRestored(ShipmentJpaEntity row) {
        Instant undone = corrections.findFirstByShipmentIdOrderByCorrectedAtDescIdDesc(row.getId())
                .filter(c -> ShipmentStatus.DELIVERY_FAILED.name().equals(c.getToStatus()))
                .map(DeliveryOutcomeCorrectionJpaEntity::getUndoneDeliveredAt).orElse(null);
        if (undone != null) {
            return undone;
        }
        return records.findByShipmentId(row.getId()).map(r -> r.getRecordedAt()).orElse(null);
    }

    /** The cartons received per order line, every line of the vehicle's cartons named (0 included). */
    private Map<UUID, Integer> receivedByLine(List<DeliveryRecording.Carton> cartons, List<PackageJpaEntity> onVehicle) {
        Map<UUID, Integer> received = new LinkedHashMap<>();
        for (ShipmentExceptions.Line line : deliveries.linesOf(cartons, onVehicle)) {
            received.put(line.orderLineId(), line.receivedCartons());
        }
        return received;
    }

    /**
     * The cartons of the shipment received back on a confirmed return receipt (q2 of P6): back in stock, or found
     * opened by the receipt - read from the books by LPN ({@code inventory :: api CartonReturns}).
     */
    private Set<UUID> backInWarehouse(List<PackageJpaEntity> onVehicle) {
        Map<String, UUID> byLpn = new HashMap<>();
        onVehicle.stream().filter(p -> p.getLpn() != null).forEach(p -> byLpn.put(p.getLpn(), p.getId()));
        if (byLpn.isEmpty()) {
            return Set.of();
        }
        return cartonReturns.findAll(byLpn.keySet()).stream()
                .filter(c -> "IN_STOCK".equals(c.status()) || c.returnOpenedAt() != null)
                .map(c -> byLpn.get(c.lpn())).filter(Objects::nonNull).collect(Collectors.toSet());
    }

    private static Map<UUID, OutcomeCorrection.CartonState> statesOf(List<ShipmentCartonOutcomeJpaEntity> rows) {
        Map<UUID, OutcomeCorrection.CartonState> states = new LinkedHashMap<>();
        rows.forEach(r -> states.put(r.getPackageId(), new OutcomeCorrection.CartonState(
                DeliveryRecording.cartonOutcome(r.getOutcome()), DeliveryRecording.refusalReason(r.getRefusalReason()))));
        return states;
    }

    /** Every upload of the correction with the kind it must have been declared for. */
    private static Map<UUID, DeliveryRecords.UploadKind> kindsOf(OutcomeCorrection.Request request) {
        List<UUID> all = new ArrayList<>(request.evidenceUploadIds());
        request.cartons().forEach(c -> all.addAll(c.photoUploadIds()));
        request.incidents().forEach(i -> all.addAll(i.photoUploadIds()));
        if (all.stream().anyMatch(Objects::isNull) || new java.util.HashSet<>(all).size() != all.size()) {
            throw DeliveryRecords.filesInvalid("each upload once, in one place");
        }
        Map<UUID, DeliveryRecords.UploadKind> kinds = new LinkedHashMap<>();
        DeliveryRecords.UploadKind evidence = request.outcome() == ShipmentStatus.DELIVERY_FAILED
                ? DeliveryRecords.UploadKind.FAILURE_EVIDENCE : DeliveryRecords.UploadKind.POD;
        request.evidenceUploadIds().forEach(u -> kinds.put(u, evidence));
        request.cartons().forEach(c -> c.photoUploadIds().forEach(u -> kinds.put(u, DeliveryRecords.UploadKind.REFUSAL)));
        request.incidents().forEach(i -> i.photoUploadIds().forEach(
                u -> kinds.put(u, DeliveryRecords.UploadKind.INCIDENT)));
        return kinds;
    }

    /** Whether the first upload is kept already with this shipment: a request sent again after it committed. */
    private boolean kept(UUID shipmentId, UUID first, UUID by) {
        return staged.keyOf(FileCategory.DOCUMENT, by, first).map(key -> Boolean.TRUE.equals(tx.execute(status -> {
            ShipmentJpaEntity row = shipmentRows.findById(shipmentId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.SHIPMENT_NOT_FOUND));
            WarehouseScope.requireWarehouse(row.getWarehouseId());
            return proofs.findByStorageKeyAndShipmentId(key, shipmentId).isPresent()
                    || correctionFiles.findFirstByStorageKey(key).flatMap(f -> corrections.findById(f.getCorrectionId()))
                            .filter(c -> c.getShipmentId().equals(shipmentId)).isPresent();
        }))).orElse(false);
    }
}
