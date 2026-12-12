package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.IncomingFiles;
import com.stockflow.common.storage.PreparedFiles;
import com.stockflow.common.storage.StagedUploads;
import com.stockflow.common.storage.StoredFile;
import com.stockflow.common.storage.UploadSlot;
import com.stockflow.common.storage.UploadSlotRequest;
import com.stockflow.fulfillment.internal.domain.DeliveryRecording;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.Journey;
import com.stockflow.fulfillment.internal.domain.Shipment;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.entity.DeliveryPhotoJpaEntity;
import com.stockflow.fulfillment.internal.entity.DeliveryRecordJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentCartonOutcomeJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentPodFileJpaEntity;
import com.stockflow.fulfillment.internal.entity.TrackingMilestoneJpaEntity;
import com.stockflow.fulfillment.internal.entity.TransportIncidentJpaEntity;
import com.stockflow.fulfillment.internal.repository.DeliveryPhotoJpaRepository;
import com.stockflow.fulfillment.internal.repository.DeliveryRecordJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadStore;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.ParcelContents;
import com.stockflow.fulfillment.internal.repository.ShipmentCartonOutcomeJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentLocks;
import com.stockflow.fulfillment.internal.repository.ShipmentPodFileJpaRepository;
import com.stockflow.fulfillment.internal.repository.TransportIncidentJpaRepository;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.ShipmentExceptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * <b>Recording a shipment's delivery</b> - the one path for the driver on the app and for the warehouse manager
 * entering it from the paper on the driver's behalf (kltn-docs 09 §4.3 steps 1-5, 9, BR-28, BR-46, BR-50, BR-52,
 * BR-53, BR-55; XR-3, XR-5, GT-16; delivery round P5). {@link DeliveryRecording} holds the rules; this class reads what
 * they are checked against and writes what they allow.
 *
 * <p>As every attachment of this codebase: the files - proofs of delivery, failure photos, refused cartons' photos,
 * incident photos, all uploaded first through {@link #beginUpload} with the kind they are for - are checked, scanned
 * and stored with no transaction held ({@link PreparedFiles}), then the whole record is written in ONE short
 * transaction and the files adopted only if it commits. A request sent again after it committed is answered from what
 * it made (its first upload is found on the record); any other second record is {@code SHIPMENT_ALREADY_SETTLED}.</p>
 *
 * <p>Lock order: the trip's row, then the shipment's, then (through {@code OrderService}) the order's - the handover's
 * order, so the two never deadlock; "Về kho" takes the trip's row first too, so it never passes a delivery being
 * recorded. Write order (foreign keys, {@code order_inserts}): the record, its carton rows, its incidents, the files,
 * then the shipment - the record checks the shipment is still HANDED_OVER ({@code tg_delivery_record_check}) and the
 * database checks the whole at commit ({@code tg_delivery_record_complete}, {@code tg_shipment_outcome_recorded}).</p>
 */
@Service
@Transactional(readOnly = true)
public class DeliveryRecords {

    private static final Logger log = LoggerFactory.getLogger(DeliveryRecords.class);

    /** What an upload is declared for (09 §4.3): its kind is kept with the slot and checked when it is attached. */
    public enum UploadKind {
        POD, FAILURE_EVIDENCE, REFUSAL, INCIDENT;

        String purpose() {
            return "delivery:" + name();
        }

        /**
         * @throws BusinessException {@code VALIDATION_FAILED} (field {@code kind})
         */
        public static UploadKind of(String raw) {
            try {
                return valueOf(Objects.requireNonNull(raw).strip().toUpperCase(Locale.ROOT));
            } catch (RuntimeException e) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Unknown upload kind",
                        List.of(FieldError.of("kind", "one of POD, FAILURE_EVIDENCE, REFUSAL, INCIDENT")));
            }
        }
    }

    /** Who records it: the trip's driver on the app, or the warehouse manager on the driver's behalf (GT-16). */
    public enum Recorder { DRIVER, ON_BEHALF }

    /**
     * A delivery as asked.
     *
     * @param version      the trip's version (the driver) or the shipment's (on behalf)
     * @param onBehalfNote why the warehouse manager enters it (on behalf only, required, at most 500 characters)
     */
    public record Recording(DeliveryRecording.Request request, Long version, String onBehalfNote) { }

    /** A trip as the record left it. */
    public record Recorded(DispatchLoadJpaEntity header, DispatchLoad load) { }

    /** A carton of a shipment on its trip's vehicle, as the driver and the warehouse list them. */
    public record CartonLine(UUID packageId, String labelCode, String lpn, String sku, String productName) { }

    /** A file of a delivery record: a proof of delivery, a failure photo, a refused carton's photo, an incident's. */
    public record FileView(UUID fileId, String fileName, String contentType) { }

    /** One carton of a delivery record. */
    public record CartonView(UUID packageId, String labelCode, String lpn, String sku, String productName,
                             String outcome, String refusalReason, String note, List<FileView> photos) { }

    /** A shipment's delivery record as the back office reads it (contract P5: {@code ShipmentResponse.deliveryRecord}). */
    public record RecordView(String result, Instant recordedAt, String recordedByName, boolean enteredOnBehalf,
                             String onBehalfNote, LocalDate deliveredOn, String failureReason, String failureNote,
                             String reservation, List<FileView> podFiles, List<FileView> evidenceFiles,
                             List<CartonView> cartons, int receivedCartons, int refusedCartons,
                             int missingCartons, CurrentView current) { }

    /**
     * The result in force after the warehouse manager's corrections (contract P6 {@code deliveryRecord.current}): the
     * shipment's status and its carton rows not superseded - a carton refused again for the same criterion shows the
     * photos taken before.
     */
    public record CurrentView(String status, List<CartonView> cartons, int receivedCartons, int refusedCartons,
                              int missingCartons) { }

    /** One stop's record in short, for the driver's trip and the customer (counts of the current carton outcomes). */
    public record StopRecord(String result, LocalDate deliveredOn, int receivedCartons, int refusedCartons,
                             int missingCartons) { }

    /** A transport incident as the load's page lists it. */
    public record IncidentView(UUID incidentId, String type, String cause, UUID shipmentId, String shipmentCode,
                               List<IncidentPackage> packages, List<FileView> photos, Instant recordedAt,
                               String recordedByName, boolean enteredByManager, Instant cancelledAt,
                               String cancelReason) { }

    /** A carton of an incident. */
    public record IncidentPackage(UUID packageId, String labelCode, String lpn) { }

    private final DispatchLoadJpaRepository loads;
    private final DispatchLoadStore store;
    private final TripJourneys journeys;
    private final ShipmentLocks locks;
    private final ShipmentJpaRepository shipments;
    private final PackageJpaRepository packages;
    private final PlanVehicles planVehicles;
    private final ParcelContents contents;
    private final DeliveryRecordJpaRepository records;
    private final ShipmentCartonOutcomeJpaRepository cartonOutcomes;
    private final DeliveryPhotoJpaRepository photos;
    private final TransportIncidentJpaRepository incidents;
    private final ShipmentPodFileJpaRepository proofs;
    private final ShipmentTimeline timeline;
    private final OrderService orders;
    private final com.stockflow.product.api.ProductService products;
    private final com.stockflow.identity.api.IdentityService identities;
    private final FileTransfers transfers;
    private final StagedUploads staged;
    private final TransactionOperations tx;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    DeliveryRecords(DispatchLoadJpaRepository loads, DispatchLoadStore store, TripJourneys journeys, ShipmentLocks locks,
                    ShipmentJpaRepository shipments, PackageJpaRepository packages, PlanVehicles planVehicles,
                    ParcelContents contents, DeliveryRecordJpaRepository records,
                    ShipmentCartonOutcomeJpaRepository cartonOutcomes, DeliveryPhotoJpaRepository photos,
                    TransportIncidentJpaRepository incidents, ShipmentPodFileJpaRepository proofs,
                    ShipmentTimeline timeline, OrderService orders, com.stockflow.product.api.ProductService products,
                    com.stockflow.identity.api.IdentityService identities, FileTransfers transfers,
                    StagedUploads staged, TransactionOperations tx, Clock clock) {
        this.loads = loads;
        this.store = store;
        this.journeys = journeys;
        this.locks = locks;
        this.shipments = shipments;
        this.packages = packages;
        this.planVehicles = planVehicles;
        this.contents = contents;
        this.records = records;
        this.cartonOutcomes = cartonOutcomes;
        this.photos = photos;
        this.incidents = incidents;
        this.proofs = proofs;
        this.timeline = timeline;
        this.orders = orders;
        this.products = products;
        this.identities = identities;
        this.transfers = transfers;
        this.staged = staged;
        this.tx = tx;
        this.clock = clock;
    }

    // ---- uploads ---------------------------------------------------------------------------------------------------

    /**
     * A slot to upload one file of a delivery straight to the object store, remembering what it is for ({@code kind};
     * null: anything - the warehouse manager's slot of before). The caller has checked who may upload.
     */
    public UploadSlot beginUpload(UploadKind kind, UploadSlotRequest request, UUID by) {
        return staged.begin(FileCategory.DOCUMENT, by, request, kind == null ? null : kind.purpose());
    }

    /**
     * The driver's slot: their trip, out (DISPATCHED).
     *
     * @throws BusinessException {@code LOAD_NOT_FOUND}; {@code TRACKING_MILESTONE_LOAD_NOT_DISPATCHED}
     */
    public UploadSlot beginDriverUpload(UUID loadId, UploadKind kind, UploadSlotRequest request, CurrentUser driver) {
        DispatchLoadJpaEntity header = driversTrip(loadId, driver);
        if (header.getStatus() != com.stockflow.fulfillment.internal.domain.LoadStatus.DISPATCHED) {
            throw new BusinessException(ErrorCode.TRACKING_MILESTONE_LOAD_NOT_DISPATCHED, ("Load %s is %s: files of a "
                    + "delivery are uploaded while the vehicle is out").formatted(header.getCode(), header.getStatus()));
        }
        return beginUpload(Objects.requireNonNull(kind, "kind"), request, driver.userId());
    }

    // ---- recording -------------------------------------------------------------------------------------------------

    /**
     * Records the delivery of {@code shipmentId} on the trip {@code loadId}: the driver's (their trip, the trip's
     * version), or the warehouse manager's on their behalf (a trip of their warehouses, the shipment's version; the
     * DEPARTED and ARRIVED milestones entered with it when missing).
     *
     * @throws BusinessException {@code LOAD_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE}; {@code OPTIMISTIC_LOCK};
     *         {@code SHIPMENT_ALREADY_SETTLED}; the refusals of {@link DeliveryRecording}
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Recorded record(UUID loadId, UUID shipmentId, Recording recording, Recorder recorder, CurrentUser actor) {
        Objects.requireNonNull(recording.request(), "request");
        String why = recording.onBehalfNote() == null || recording.onBehalfNote().isBlank() ? null
                : recording.onBehalfNote().strip();
        if (recorder == Recorder.ON_BEHALF && (why == null || why.length() > 500)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A delivery entered on the driver's behalf says why "
                    + "(GT-16)", List.of(FieldError.of("onBehalfNote", "required, at most 500 characters")));
        }
        Map<UUID, UploadKind> kinds = kindsOf(recording.request());
        List<UUID> uploads = new ArrayList<>(kinds.keySet());
        Recorded again = alreadyMade(loadId, shipmentId, uploads, actor.userId());
        if (again != null) {
            return again;
        }
        try (PreparedFiles prepared = prepare(uploads, kinds, actor.userId())) {
            Map<UUID, StoredFile> files = new HashMap<>();
            for (int i = 0; i < uploads.size(); i++) {
                files.put(uploads.get(i), prepared.files().get(i).file());
            }
            return tx.execute(status -> {
                Recorded made = write(loadId, shipmentId, recording, recorder, recorder == Recorder.ON_BEHALF ? why
                        : null, files, actor);
                prepared.adopt();
                return made;
            });
        }
    }

    private Recorded write(UUID loadId, UUID shipmentId, Recording recording, Recorder recorder, String why,
                           Map<UUID, StoredFile> files, CurrentUser actor) {
        DeliveryRecording.Request request = recording.request();
        DispatchLoadJpaEntity header = lockTrip(loadId, recorder, actor);
        DispatchLoad load = store.load(header);
        if (recorder == Recorder.DRIVER && !Objects.equals(recording.version(), header.getVersion())) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, ("Load %s changed since version %s (now %d): look at "
                    + "the trip again").formatted(load.code(), recording.version(), header.getVersion()));
        }
        Journey journey = journeys.journeyOf(load);
        ShipmentJpaEntity row = locks.lock(Set.of(shipmentId)).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.SHIPMENT_NOT_FOUND));
        DeliveryRecording.requireRecordable(new DeliveryRecording.Stop(load.code(), load.status(), journey.departed(),
                row.getCode(), row.getStatus(), load.activeShipments().contains(shipmentId),
                journey.arrived(shipmentId)), recorder == Recorder.DRIVER);
        if (recorder == Recorder.ON_BEHALF && !Objects.equals(recording.version(), row.getVersion())) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, ("Shipment %s changed since version %s (now %d): "
                    + "look at it again").formatted(row.getCode(), recording.version(), row.getVersion()));
        }
        TrackingMilestoneJpaEntity arrived = recorder == Recorder.ON_BEHALF
                ? journeys.enterForDelivery(load, shipmentId, why, actor)
                : journeys.arrivedMilestone(shipmentId).orElseThrow(() -> new IllegalStateException("arrived"));
        List<PackageJpaEntity> onVehicle = cartonsOnVehicle(header, List.of(shipmentId))
                .getOrDefault(shipmentId, List.of());
        Set<UUID> vehicleIds = onVehicle.stream().map(PackageJpaEntity::getId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        DeliveryRecording.Counts counts = DeliveryRecording.check(request, vehicleIds, standingIncidentCartons(loadId));

        Instant now = clock.instant();
        UUID by = actor.userId();
        LocalDate deliveredOn = request.result() == DeliveryRecording.Result.FAILED ? null
                : BusinessCalendar.date(now);
        DeliveryRecordJpaEntity record = records.saveAndFlush(new DeliveryRecordJpaEntity(Identifiers.newId(),
                shipmentId, loadId, arrived.getId(), request.result().name(),
                request.failureReason() == null ? null : request.failureReason().name(), request.failureNote(),
                request.reservation(), deliveredOn, by, now, recorder == Recorder.ON_BEHALF, why));

        Map<UUID, UUID> outcomeIdOf = new HashMap<>();
        List<ShipmentCartonOutcomeJpaEntity> cartonRows = new ArrayList<>();
        for (DeliveryRecording.Carton c : request.cartons()) {
            UUID id = Identifiers.newId();
            outcomeIdOf.put(c.packageId(), id);
            cartonRows.add(new ShipmentCartonOutcomeJpaEntity(id, shipmentId, c.packageId(), record.getId(),
                    c.outcome().name(), c.refusalReason() == null ? null : c.refusalReason().name(), c.note(), by,
                    now));
        }
        cartonOutcomes.saveAllAndFlush(cartonRows);

        List<TransportIncidentJpaEntity> incidentRows = new ArrayList<>();
        Map<UUID, DeliveryRecording.Incident> incidentOf = new LinkedHashMap<>();
        for (DeliveryRecording.Incident incident : request.incidents()) {
            TransportIncidentJpaEntity made = new TransportIncidentJpaEntity(Identifiers.newId(), loadId,
                    header.getVehicleId(), header.getDriverUserId(), shipmentId, record.getId(), incident.type().name(),
                    incident.cause(), new LinkedHashSet<>(incident.packageIds()), by, now,
                    recorder == Recorder.ON_BEHALF);
            incidentRows.add(made);
            incidentOf.put(made.getId(), incident);
        }
        incidents.saveAllAndFlush(incidentRows);

        List<DeliveryPhotoJpaEntity> photoRows = new ArrayList<>();
        request.evidenceUploadIds().forEach(u -> photoRows.add(photo(DeliveryPhotoJpaEntity.Kind.FAILURE_EVIDENCE,
                record.getId(), files.get(u), by, now)));
        request.cartons().forEach(c -> c.photoUploadIds().forEach(u -> photoRows.add(photo(
                DeliveryPhotoJpaEntity.Kind.REFUSAL, outcomeIdOf.get(c.packageId()), files.get(u), by, now))));
        incidentOf.forEach((id, incident) -> incident.photoUploadIds().forEach(u -> photoRows.add(photo(
                DeliveryPhotoJpaEntity.Kind.INCIDENT, id, files.get(u), by, now))));
        photos.saveAllAndFlush(photoRows);
        proofs.saveAllAndFlush(request.podUploadIds().stream().map(u -> {
            StoredFile f = files.get(u);
            return new ShipmentPodFileJpaEntity(Identifiers.newId(), shipmentId, f.key(), f.originalName(),
                    f.contentType(), f.sizeBytes(), by, now).ofRecord(record.getId());
        }).toList());

        Shipment shipment = row.toDomain();
        ShipmentStatus before = shipment.status();
        shipment.recordDelivery(request.result(), request.failureReason(), request.failureNote(), by, now);
        OrderSummary order = tellOrder(row, request, counts, onVehicle, deliveredOn, by, now);
        row.apply(shipment);
        shipments.saveAndFlush(row);
        timeline.record(shipment, before, order, null, load.code());

        header.touchedAt(now);
        header = loads.saveAndFlush(header);
        log.info("Shipment {} on load {}: {} recorded{} ({} received, {} refused, {} missing)", row.getCode(),
                load.code(), request.result(), recorder == Recorder.ON_BEHALF ? " on behalf" : "", counts.received(),
                counts.refused(), counts.missing());
        return new Recorded(header, store.load(header));
    }

    /**
     * The order follows in this transaction (A1). DELIVERED and FAILED as the warehouse manager's outcome did before
     * ({@code ShipmentService.tellOrder}: a shipment the order knows, or the order's own outcome for a shipment handed
     * over as the whole order); DELIVERED_WITH_EXCEPTIONS with the cartons received per line - only on a shipment the
     * order knows.
     */
    private OrderSummary tellOrder(ShipmentJpaEntity row, DeliveryRecording.Request request,
                                   DeliveryRecording.Counts counts, List<PackageJpaEntity> onVehicle,
                                   LocalDate deliveredOn, UUID by, Instant at) {
        OrderSummary order = orders.findById(row.getOrderId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + row.getOrderId()));
        boolean known = order.lifecycle() != null && order.lifecycle().shipments().stream()
                .anyMatch(s -> s.shipmentId().equals(row.getId()));
        boolean orderHasNone = order.lifecycle() == null || order.lifecycle().shipments().isEmpty();
        com.stockflow.order.api.DeliveryFailureReason reason = request.failureReason() == null ? null
                : com.stockflow.order.api.DeliveryFailureReason.valueOf(request.failureReason().name());
        if (!known) {
            long others = shipments.findByOrderIdOrderByReadyAtAscIdAsc(row.getOrderId()).stream()
                    .filter(s -> !s.getId().equals(row.getId()) && s.getStatus() != ShipmentStatus.CANCELLED).count();
            if (!(row.isWholeOrderHandover() || orderHasNone) || others > 0 || !orderHasNone
                    || request.result() == DeliveryRecording.Result.DELIVERED_WITH_EXCEPTIONS) {
                throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT, ("Shipment %s left before shipments were "
                        + "recorded on the order: its delivery is the order's, recorded whole (no exceptions by carton)")
                        .formatted(row.getCode()));
            }
            return request.result() == DeliveryRecording.Result.DELIVERED
                    ? orders.recordDelivery(row.getOrderId(), at, by)
                    : orders.recordDeliveryFailure(row.getOrderId(), reason, request.failureNote(), at, by);
        }
        return switch (request.result()) {
            case DELIVERED -> orders.recordShipmentDelivered(row.getOrderId(), row.getId(), at, by);
            case FAILED -> orders.recordShipmentDeliveryFailed(row.getOrderId(), row.getId(), reason,
                    request.failureNote(), at, by);
            case DELIVERED_WITH_EXCEPTIONS -> orders.recordShipmentDeliveredWithExceptions(new ShipmentExceptions(
                    row.getOrderId(), row.getId(), deliveredOn, counts.received(), counts.refused(), counts.missing(),
                    linesOf(request.cartons(), onVehicle), at, by));
        };
    }

    /** The cartons by order line: what each carton carries (its contents' line), counted by outcome. */
    List<ShipmentExceptions.Line> linesOf(List<DeliveryRecording.Carton> cartons,
                                                 List<PackageJpaEntity> onVehicle) {
        List<UUID> ids = onVehicle.stream().map(PackageJpaEntity::getId).toList();
        Map<UUID, UUID> lineOf = new HashMap<>();
        contents.of(ids).forEach(l -> lineOf.putIfAbsent(l.packageId(), l.orderLineId()));
        Map<UUID, ParcelContents.Carton> carried = contents.cartons(ids);
        Map<UUID, int[]> counts = new LinkedHashMap<>();
        Map<UUID, Map<String, Integer>> refusedBy = new HashMap<>();
        Map<UUID, String> skuOf = new HashMap<>();
        for (DeliveryRecording.Carton c : cartons) {
            UUID line = lineOf.get(c.packageId());
            if (line == null) {
                continue; // a carton of before with no contents on record: in the shipment's totals only
            }
            ParcelContents.Carton content = carried.get(c.packageId());
            if (content != null && content.sku() != null) {
                skuOf.putIfAbsent(line, content.sku());
            }
            int[] n = counts.computeIfAbsent(line, k -> new int[3]);
            n[c.outcome().ordinal()]++;
            if (c.refusalReason() != null) {
                refusedBy.computeIfAbsent(line, k -> new TreeMap<>()).merge(c.refusalReason().name(), 1, Integer::sum);
            }
        }
        return counts.entrySet().stream().map(e -> new ShipmentExceptions.Line(e.getKey(), skuOf.get(e.getKey()),
                e.getValue()[DeliveryRecording.CartonOutcome.RECEIVED.ordinal()],
                e.getValue()[DeliveryRecording.CartonOutcome.REFUSED.ordinal()],
                e.getValue()[DeliveryRecording.CartonOutcome.MISSING.ordinal()],
                refusedBy.getOrDefault(e.getKey(), Map.of()))).toList();
    }

    // ---- transport incidents on their own ---------------------------------------------------------------------------

    /**
     * A transport incident recorded on its own (BR-53): by the driver on the road (their trip, out), or by the warehouse
     * manager (a trip of their warehouses that left - out or back). Its cartons are the trip's (of the shipment it
     * names). Moves the trip's version.
     *
     * @throws BusinessException {@code LOAD_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE}; {@code OPTIMISTIC_LOCK};
     *         {@code TRACKING_MILESTONE_LOAD_NOT_DISPATCHED}; {@code SHIPMENT_NOT_ON_TRIP}; the refusals of
     *         {@link DeliveryRecording#checkIncident}
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Recorded recordIncident(UUID loadId, DeliveryRecording.Incident incident, UUID shipmentId, Long version,
                                   Recorder recorder, CurrentUser actor) {
        Objects.requireNonNull(incident, "incident");
        List<UUID> uploads = incident.photoUploadIds();
        Map<UUID, UploadKind> kinds = new LinkedHashMap<>();
        uploads.forEach(u -> kinds.put(u, UploadKind.INCIDENT));
        if (kinds.size() != uploads.size()) {
            throw new BusinessException(ErrorCode.DELIVERY_FILES_INVALID, "Each photo once",
                    List.of(FieldError.of("photoUploadIds", "each upload once")),
                    Map.<String, Object>of("field", "photoUploadIds"));
        }
        try (PreparedFiles prepared = prepare(uploads, kinds, actor.userId())) {
            return tx.execute(status -> {
                DispatchLoadJpaEntity header = lockTrip(loadId, recorder, actor);
                DispatchLoad load = store.load(header);
                if (!Objects.equals(version, header.getVersion())) {
                    throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, ("Load %s changed since version %s (now %d):"
                            + " look at the trip again").formatted(load.code(), version, header.getVersion()));
                }
                boolean open = load.status() == com.stockflow.fulfillment.internal.domain.LoadStatus.DISPATCHED
                        || recorder == Recorder.ON_BEHALF
                        && load.status() == com.stockflow.fulfillment.internal.domain.LoadStatus.COMPLETED;
                if (!open) {
                    throw new BusinessException(ErrorCode.TRACKING_MILESTONE_LOAD_NOT_DISPATCHED, ("Load %s is %s: a "
                            + "transport incident is recorded on a trip that left").formatted(load.code(),
                            load.status()));
                }
                List<UUID> onTrip = load.activeShipments();
                if (shipmentId != null && !onTrip.contains(shipmentId)) {
                    throw new BusinessException(ErrorCode.SHIPMENT_NOT_ON_TRIP, "Shipment %s is not on load %s"
                            .formatted(shipmentId, load.code()));
                }
                Set<UUID> cartons = cartonsOnVehicle(header, shipmentId == null ? onTrip : List.of(shipmentId))
                        .values().stream().flatMap(List::stream).map(PackageJpaEntity::getId)
                        .collect(Collectors.toSet());
                DeliveryRecording.checkIncident(incident, cartons);
                Instant now = clock.instant();
                TransportIncidentJpaEntity made = incidents.saveAndFlush(new TransportIncidentJpaEntity(
                        Identifiers.newId(), loadId, header.getVehicleId(), header.getDriverUserId(), shipmentId, null,
                        incident.type().name(), incident.cause(), new LinkedHashSet<>(incident.packageIds()),
                        actor.userId(), now, recorder == Recorder.ON_BEHALF));
                photos.saveAllAndFlush(prepared.files().stream().map(f -> photo(DeliveryPhotoJpaEntity.Kind.INCIDENT,
                        made.getId(), f.file(), actor.userId(), now)).toList());
                header.touchedAt(now);
                DispatchLoadJpaEntity saved = loads.saveAndFlush(header);
                prepared.adopt();
                log.info("Load {}: transport incident {} ({} carton(s)){}", load.code(), incident.type(),
                        incident.packageIds().size(), recorder == Recorder.ON_BEHALF ? " by the warehouse manager" : "");
                return new Recorded(saved, store.load(saved));
            });
        }
    }

    // ---- reading ---------------------------------------------------------------------------------------------------

    /**
     * The cartons of a shipment on the driver's trip (their trip, the shipment on it).
     *
     * @throws BusinessException {@code LOAD_NOT_FOUND}; {@code SHIPMENT_NOT_ON_TRIP}
     */
    public List<CartonLine> driverCartons(UUID loadId, UUID shipmentId, CurrentUser driver) {
        DispatchLoadJpaEntity header = driversTrip(loadId, driver);
        if (!store.load(header).activeShipments().contains(shipmentId)) {
            throw new BusinessException(ErrorCode.SHIPMENT_NOT_ON_TRIP, "Shipment %s is not on load %s"
                    .formatted(shipmentId, header.getCode()));
        }
        return cartonLines(cartonsOnVehicle(header, List.of(shipmentId)).getOrDefault(shipmentId, List.of()));
    }

    /**
     * The cartons of a shipment on its trip's vehicle (the warehouse's list; every shipping carton of one not on a trip).
     *
     * @throws BusinessException {@code SHIPMENT_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE}
     */
    public List<CartonLine> shipmentCartons(UUID shipmentId) {
        ShipmentJpaEntity row = shipments.findById(shipmentId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SHIPMENT_NOT_FOUND));
        WarehouseScope.requireWarehouse(row.getWarehouseId());
        DispatchLoadJpaEntity header = tripOf(row);
        List<PackageJpaEntity> own = header == null ? packages.findByShipmentIdOrderByPackageNoAsc(shipmentId).stream()
                .filter(p -> p.getStatus().ships()).toList()
                : cartonsOnVehicle(header, List.of(shipmentId)).getOrDefault(shipmentId, List.of());
        return cartonLines(own);
    }

    /**
     * The shipment's delivery record as the back office reads it - what the driver (or the warehouse manager on their
     * behalf) recorded, never changed (BR-50) - with the result in force after the corrections beside it (P6); null
     * while it has none.
     */
    public RecordView view(UUID shipmentId) {
        DeliveryRecordJpaEntity record = records.findByShipmentId(shipmentId).orElse(null);
        if (record == null) {
            return null;
        }
        List<ShipmentCartonOutcomeJpaEntity> all = cartonOutcomes.findByShipmentIdOrderByRecordedAtAscIdAsc(shipmentId);
        Map<UUID, List<FileView>> photosOf = all.isEmpty() ? Map.of()
                : photos.findByCartonOutcomeIdInOrderByUploadedAtAscIdAsc(all.stream()
                        .map(ShipmentCartonOutcomeJpaEntity::getId).toList()).stream()
                .collect(Collectors.groupingBy(DeliveryPhotoJpaEntity::getCartonOutcomeId, LinkedHashMap::new,
                        Collectors.mapping(DeliveryRecords::fileOf, Collectors.toList())));
        // A carton's photos: its row's own, else those of its latest earlier row refused for the same criterion.
        Map<UUID, List<FileView>> shown = new HashMap<>();
        Map<UUID, ShipmentCartonOutcomeJpaEntity> previous = new HashMap<>();
        for (ShipmentCartonOutcomeJpaEntity row : all) {
            List<FileView> own = photosOf.getOrDefault(row.getId(), List.of());
            ShipmentCartonOutcomeJpaEntity before = previous.get(row.getPackageId());
            shown.put(row.getId(), !own.isEmpty() || before == null
                    || !Objects.equals(before.getRefusalReason(), row.getRefusalReason())
                    ? own : shown.getOrDefault(before.getId(), List.of()));
            previous.put(row.getPackageId(), row);
        }
        Map<UUID, CartonLine> lines = cartonLines(packages.findAllById(all.stream()
                .map(ShipmentCartonOutcomeJpaEntity::getPackageId).distinct().toList())).stream()
                .collect(Collectors.toMap(CartonLine::packageId, l -> l, (a, b) -> a));
        List<ShipmentCartonOutcomeJpaEntity> recorded = all.stream()
                .filter(c -> record.getId().equals(c.getDeliveryRecordId())).toList();
        List<ShipmentCartonOutcomeJpaEntity> current = all.stream().filter(c -> c.getSupersededAt() == null).toList();
        List<FileView> pods = proofs.findByShipmentIdOrderByUploadedAtAscIdAsc(shipmentId).stream()
                .filter(f -> record.getId().equals(f.getDeliveryRecordId()))
                .map(f -> new FileView(f.getId(), f.getFileName(), f.getContentType())).toList();
        List<FileView> evidence = photos.findByDeliveryRecordIdOrderByUploadedAtAscIdAsc(record.getId()).stream()
                .map(DeliveryRecords::fileOf).toList();
        String name = record.getRecordedBy() == null ? null
                : identities.displayNames(Set.of(record.getRecordedBy())).get(record.getRecordedBy());
        StopRecord counts = summarize(record, recorded);
        StopRecord now = summarize(record, current);
        String status = shipments.findById(shipmentId).map(s -> s.getStatus().name()).orElse(null);
        return new RecordView(record.getResult(), record.getRecordedAt(), name, record.isEnteredOnBehalf(),
                record.getOnBehalfNote(), record.getDeliveredOn(), record.getFailureReason(), record.getFailureNote(),
                record.getReceiptReservation(), pods, evidence, cartonViews(recorded, lines, shown),
                counts.receivedCartons(), counts.refusedCartons(), counts.missingCartons(),
                new CurrentView(status, cartonViews(current, lines, shown), now.receivedCartons(),
                        now.refusedCartons(), now.missingCartons()));
    }

    private static List<CartonView> cartonViews(List<ShipmentCartonOutcomeJpaEntity> rows, Map<UUID, CartonLine> lines,
                                                Map<UUID, List<FileView>> photosOf) {
        return rows.stream()
                .sorted(Comparator.comparing((ShipmentCartonOutcomeJpaEntity c) -> {
                    CartonLine l = lines.get(c.getPackageId());
                    return l == null || l.labelCode() == null ? "" : l.labelCode();
                }).thenComparing(ShipmentCartonOutcomeJpaEntity::getPackageId))
                .map(c -> {
                    CartonLine l = lines.get(c.getPackageId());
                    return new CartonView(c.getPackageId(), l == null ? null : l.labelCode(), l == null ? null : l.lpn(),
                            l == null ? null : l.sku(), l == null ? null : l.productName(), c.getOutcome(),
                            c.getRefusalReason(), c.getNote(), photosOf.getOrDefault(c.getId(), List.of()));
                }).toList();
    }

    /** The records of these shipments in short (result, day, current carton counts), by shipment. */
    public Map<UUID, StopRecord> stopRecords(Collection<UUID> shipmentIds) {
        if (shipmentIds == null || shipmentIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, List<ShipmentCartonOutcomeJpaEntity>> byShipment = cartonOutcomes
                .findByShipmentIdInAndSupersededAtIsNull(shipmentIds).stream()
                .collect(Collectors.groupingBy(ShipmentCartonOutcomeJpaEntity::getShipmentId));
        Map<UUID, StopRecord> out = new HashMap<>();
        records.findByShipmentIdIn(shipmentIds).forEach(r -> out.put(r.getShipmentId(),
                summarize(r, byShipment.getOrDefault(r.getShipmentId(), List.of()))));
        return out;
    }

    /** The trip's transport incidents, oldest first, with their cartons and photos. */
    public List<IncidentView> incidentsOf(UUID loadId) {
        List<TransportIncidentJpaEntity> found = incidents.findByLoadIdOrderByRecordedAtAscIdAsc(loadId);
        if (found.isEmpty()) {
            return List.of();
        }
        Map<UUID, List<FileView>> photosOf = photos.findByIncidentIdInOrderByUploadedAtAscIdAsc(found.stream()
                        .map(TransportIncidentJpaEntity::getId).toList()).stream()
                .collect(Collectors.groupingBy(DeliveryPhotoJpaEntity::getIncidentId,
                        Collectors.mapping(DeliveryRecords::fileOf, Collectors.toList())));
        Map<UUID, PackageJpaEntity> cartons = packages.findAllById(found.stream()
                        .flatMap(i -> i.getPackageIds().stream()).collect(Collectors.toSet())).stream()
                .collect(Collectors.toMap(PackageJpaEntity::getId, p -> p));
        Map<UUID, String> codes = shipments.findByIdIn(found.stream().map(TransportIncidentJpaEntity::getShipmentId)
                        .filter(Objects::nonNull).collect(Collectors.toSet())).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, ShipmentJpaEntity::getCode));
        Set<UUID> people = found.stream().map(TransportIncidentJpaEntity::getRecordedBy).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identities.displayNames(people);
        return found.stream().map(i -> new IncidentView(i.getId(), i.getType(), i.getCause(), i.getShipmentId(),
                codes.get(i.getShipmentId()), i.getPackageIds().stream().map(cartons::get).filter(Objects::nonNull)
                        .sorted(Comparator.comparing(PackageJpaEntity::getLabelCode,
                                Comparator.nullsLast(Comparator.<String>naturalOrder())))
                        .map(p -> new IncidentPackage(p.getId(), p.getLabelCode(), p.getLpn())).toList(),
                photosOf.getOrDefault(i.getId(), List.of()), i.getRecordedAt(), names.get(i.getRecordedBy()),
                i.isEnteredByManager(), i.getCancelledAt(), i.getCancelReason())).toList();
    }

    /**
     * A link saving a file of the shipment's delivery (a proof of delivery, a failure photo, a refused carton's photo,
     * a photo of an incident of the shipment) under its name.
     *
     * @throws BusinessException {@code SHIPMENT_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE}; {@code NOT_FOUND}
     */
    public com.stockflow.common.storage.DownloadLink shipmentFileLink(UUID shipmentId, UUID fileId) {
        ShipmentJpaEntity row = shipments.findById(shipmentId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SHIPMENT_NOT_FOUND));
        WarehouseScope.requireWarehouse(row.getWarehouseId());
        var pod = proofs.findById(fileId).filter(f -> f.getShipmentId().equals(shipmentId));
        if (pod.isPresent()) {
            return transfers.downloadLink(pod.get().getStorageKey(), pod.get().getFileName());
        }
        DeliveryPhotoJpaEntity photo = photos.findById(fileId).filter(p -> photoOfShipment(p, shipmentId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No file " + fileId));
        return transfers.downloadLink(photo.getStorageKey(), photo.getFileName());
    }

    /**
     * A link saving a photo of one of the trip's transport incidents.
     *
     * @throws BusinessException {@code LOAD_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE}; {@code NOT_FOUND}
     */
    public com.stockflow.common.storage.DownloadLink incidentFileLink(UUID loadId, UUID fileId) {
        DispatchLoadJpaRepository.LoadKey key = loads.findKeyById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(key.getWarehouseId());
        DeliveryPhotoJpaEntity photo = photos.findById(fileId)
                .filter(p -> p.getIncidentId() != null && incidents.findById(p.getIncidentId())
                        .map(i -> i.getLoadId().equals(loadId)).orElse(false))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No file " + fileId));
        return transfers.downloadLink(photo.getStorageKey(), photo.getFileName());
    }

    // ---- shared pieces ---------------------------------------------------------------------------------------------

    /**
     * The cartons of each shipment on this trip's vehicle: those its plan placed there (a shipment may span vehicles,
     * LP-3), every shipping carton of the shipment on a trip with no plan - as {@code tg_delivery_record_complete}
     * reads them.
     */
    Map<UUID, List<PackageJpaEntity>> cartonsOnVehicle(DispatchLoadJpaEntity header, Collection<UUID> shipmentIds) {
        if (shipmentIds.isEmpty()) {
            return Map.of();
        }
        Set<UUID> placedHere = header.getLoadPlanVehicleId() == null ? null : planVehicles.read(header).placedHere();
        return packages.findByShipmentIdIn(shipmentIds).stream().filter(p -> p.getStatus().ships())
                .filter(p -> placedHere == null || placedHere.contains(p.getId()))
                .sorted(Comparator.comparing(PackageJpaEntity::getLabelCode,
                        Comparator.nullsLast(Comparator.<String>naturalOrder())))
                .collect(Collectors.groupingBy(PackageJpaEntity::getShipmentId, LinkedHashMap::new,
                        Collectors.toList()));
    }

    private List<CartonLine> cartonLines(List<PackageJpaEntity> own) {
        if (own.isEmpty()) {
            return List.of();
        }
        Map<UUID, ParcelContents.Carton> carried = contents.cartons(own.stream().map(PackageJpaEntity::getId).toList());
        Set<String> skus = carried.values().stream().map(ParcelContents.Carton::sku).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<String, String> names = skus.isEmpty() ? Map.of() : products.variantNamesOf(skus);
        return own.stream().sorted(Comparator.comparing(PackageJpaEntity::getLabelCode,
                        Comparator.nullsLast(Comparator.<String>naturalOrder())))
                .map(p -> {
                    ParcelContents.Carton c = carried.get(p.getId());
                    String sku = c == null ? null : c.sku();
                    return new CartonLine(p.getId(), p.getLabelCode(), p.getLpn(), sku,
                            sku == null ? null : names.get(sku));
                }).toList();
    }

    Set<UUID> standingIncidentCartons(UUID loadId) {
        return incidents.findByLoadIdOrderByRecordedAtAscIdAsc(loadId).stream()
                .filter(i -> i.getCancelledAt() == null).flatMap(i -> i.getPackageIds().stream())
                .collect(Collectors.toSet());
    }

    private static StopRecord summarize(DeliveryRecordJpaEntity record, List<ShipmentCartonOutcomeJpaEntity> current) {
        int received = 0;
        int refused = 0;
        int missing = 0;
        for (ShipmentCartonOutcomeJpaEntity c : current) {
            switch (c.getOutcome()) {
                case "RECEIVED" -> received++;
                case "REFUSED" -> refused++;
                case "MISSING" -> missing++;
                default -> { }
            }
        }
        return new StopRecord(record.getResult(), record.getDeliveredOn(), received, refused, missing);
    }

    private boolean photoOfShipment(DeliveryPhotoJpaEntity p, UUID shipmentId) {
        return switch (p.getKind()) {
            case FAILURE_EVIDENCE -> records.findById(p.getDeliveryRecordId())
                    .map(r -> r.getShipmentId().equals(shipmentId)).orElse(false);
            case REFUSAL -> cartonOutcomes.findById(p.getCartonOutcomeId())
                    .map(c -> c.getShipmentId().equals(shipmentId)).orElse(false);
            case INCIDENT -> incidents.findById(p.getIncidentId())
                    .map(i -> shipmentId.equals(i.getShipmentId())).orElse(false);
        };
    }

    private static FileView fileOf(DeliveryPhotoJpaEntity p) {
        return new FileView(p.getId(), p.getFileName(), p.getContentType());
    }

    static DeliveryPhotoJpaEntity photo(DeliveryPhotoJpaEntity.Kind kind, UUID ownerId, StoredFile f, UUID by,
                                                Instant at) {
        return new DeliveryPhotoJpaEntity(Identifiers.newId(), kind, ownerId, f.key(), f.originalName(),
                f.contentType(), f.sizeBytes(), by, at);
    }

    /** Every upload of the record with the kind it must have been declared for. */
    private static Map<UUID, UploadKind> kindsOf(DeliveryRecording.Request request) {
        List<UUID> all = request.allUploads();
        if (all.stream().anyMatch(Objects::isNull) || new java.util.HashSet<>(all).size() != all.size()) {
            throw new BusinessException(ErrorCode.DELIVERY_FILES_INVALID, "Each upload once, in one place",
                    List.of(FieldError.of("uploadIds", "each upload once")),
                    Map.<String, Object>of("field", "uploadIds"));
        }
        Map<UUID, UploadKind> kinds = new LinkedHashMap<>();
        request.podUploadIds().forEach(u -> kinds.put(u, UploadKind.POD));
        request.evidenceUploadIds().forEach(u -> kinds.put(u, UploadKind.FAILURE_EVIDENCE));
        request.cartons().forEach(c -> c.photoUploadIds().forEach(u -> kinds.put(u, UploadKind.REFUSAL)));
        request.incidents().forEach(i -> i.photoUploadIds().forEach(u -> kinds.put(u, UploadKind.INCIDENT)));
        return kinds;
    }

    /**
     * The files checked, scanned and stored, with no transaction held: each the caller's, declared for its kind (an
     * upload declared for nothing - a slot of before - is taken for any), a PDF or an image.
     *
     * @throws BusinessException {@code DELIVERY_FILES_INVALID}; {@code CONFLICT} while one is being attached
     */
    PreparedFiles prepare(List<UUID> uploads, Map<UUID, UploadKind> kinds, UUID by) {
        for (UUID upload : uploads) {
            String declared = staged.purposeOf(FileCategory.DOCUMENT, by, upload).orElse(null);
            if (declared != null && !declared.equals(kinds.get(upload).purpose())) {
                throw filesInvalid("upload " + upload + " was declared for another kind than " + kinds.get(upload));
            }
        }
        PreparedFiles prepared;
        try {
            prepared = IncomingFiles.uploaded(by, uploads).prepare(FileCategory.DOCUMENT, transfers, staged);
        } catch (BusinessException refused) {
            if (refused.errorCode() == ErrorCode.NOT_FOUND || refused.errorCode() == ErrorCode.VALIDATION_FAILED
                    || refused.errorCode() == ErrorCode.UNSUPPORTED_MEDIA_TYPE) {
                throw filesInvalid(refused.getMessage());
            }
            throw refused;
        }
        try {
            if (prepared.files().size() != uploads.size()) {
                throw new IllegalStateException("prepared " + prepared.files().size() + " of " + uploads.size());
            }
            for (PreparedFiles.PreparedFile f : prepared.files()) {
                String type = f.file().contentType();
                if (!"application/pdf".equals(type) && (type == null || !type.startsWith("image/"))) {
                    throw filesInvalid("a PDF or an image, not " + type);
                }
            }
            return prepared;
        } catch (RuntimeException ex) {
            prepared.close();
            throw ex;
        }
    }

    static BusinessException filesInvalid(String why) {
        return new BusinessException(ErrorCode.DELIVERY_FILES_INVALID, "Files of the delivery: " + why,
                List.of(FieldError.of("uploadIds", why)), Map.<String, Object>of("field", "uploadIds"));
    }

    /**
     * A request sent again after it committed: answered from what it made (its first upload is kept with the
     * shipment's record). Null when the shipment has no record made from these uploads.
     */
    private Recorded alreadyMade(UUID loadId, UUID shipmentId, List<UUID> uploads, UUID by) {
        if (uploads.isEmpty()) {
            return null;
        }
        return staged.keyOf(FileCategory.DOCUMENT, by, uploads.getFirst()).map(key -> tx.execute(status -> {
            DeliveryRecordJpaEntity record = records.findByShipmentId(shipmentId).orElse(null);
            if (record == null || !loadId.equals(record.getLoadId())) {
                return null;
            }
            boolean ours = proofs.findByStorageKeyAndShipmentId(key, shipmentId).isPresent()
                    || photos.findFirstByStorageKey(key).isPresent();
            if (!ours) {
                return null;
            }
            DispatchLoadJpaEntity header = loads.findById(loadId).orElseThrow();
            return new Recorded(header, store.load(header));
        })).orElse(null);
    }

    private DispatchLoadJpaEntity lockTrip(UUID loadId, Recorder recorder, CurrentUser actor) {
        if (recorder == Recorder.ON_BEHALF) {
            DispatchLoadJpaRepository.LoadKey key = loads.findKeyById(loadId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
            WarehouseScope.requireWarehouse(key.getWarehouseId());
        }
        DispatchLoadJpaEntity header = loads.lockById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        if (recorder == Recorder.DRIVER && !driverOf(header, actor)) {
            throw new BusinessException(ErrorCode.LOAD_NOT_FOUND);
        }
        return header;
    }

    private DispatchLoadJpaEntity driversTrip(UUID loadId, CurrentUser driver) {
        return loads.findById(loadId).filter(l -> driverOf(l, driver))
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
    }

    private static boolean driverOf(DispatchLoadJpaEntity header, CurrentUser driver) {
        return driver.userId() != null && driver.userId().equals(header.getDriverUserId())
                && DriverTrips.VISIBLE.contains(header.getStatus());
    }

    /** The trip a shipment is on now (its manifest's), or the one it left on; null for none. */
    DispatchLoadJpaEntity tripOf(ShipmentJpaEntity row) {
        return row.getLoadId() == null ? null : loads.findById(row.getLoadId()).orElse(null);
    }

    /** The trip the web on-behalf path records on: the one the shipment left on. */
    public UUID tripIdOf(UUID shipmentId) {
        ShipmentJpaEntity row = shipments.findById(shipmentId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SHIPMENT_NOT_FOUND));
        WarehouseScope.requireWarehouse(row.getWarehouseId());
        if (row.getLoadId() == null) {
            throw new BusinessException(ErrorCode.SHIPMENT_NOT_ON_TRIP, ("Shipment %s left on no trip (before loads): "
                    + "its delivery is not recorded by carton").formatted(row.getCode()));
        }
        return row.getLoadId();
    }
}
