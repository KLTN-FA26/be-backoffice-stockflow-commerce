package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.common.storage.DownloadLink;
import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.IncomingFiles;
import com.stockflow.common.storage.PreparedFiles;
import com.stockflow.common.storage.StagedUploads;
import com.stockflow.common.storage.StoredFile;
import com.stockflow.common.storage.UploadSlot;
import com.stockflow.common.storage.UploadSlotRequest;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.entity.DeliveryOutcomeCorrectionFileJpaEntity;
import com.stockflow.fulfillment.internal.entity.DeliveryOutcomeCorrectionJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentPodFileJpaEntity;
import com.stockflow.fulfillment.internal.repository.DeliveryOutcomeCorrectionFileJpaRepository;
import com.stockflow.fulfillment.internal.repository.DeliveryOutcomeCorrectionJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentPodFileJpaRepository;
import com.stockflow.identity.api.IdentityService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Every delivery outcome a person sets comes with its evidence (owner decision 2026-12-04, closes kltn-docs E16; 09
 * §4.3 steps 2 and 5, BR-28): recording a shipment DELIVERED, and every correction of an outcome in either direction,
 * take 1 to {@value #MOST} files - PDFs or images the browser uploaded first through {@link #beginUpload}. A failed
 * delivery recorded the first time and a return to the warehouse take none.
 *
 * <p>As the other attachments of this codebase: the files are checked, scanned and stored with no transaction held
 * ({@link PreparedFiles}), then the outcome and its files are written in ONE short transaction - the outcome through
 * {@link Shipments}, which locks the shipment and moves the order with it - and the files are adopted only if it
 * commits. So there is never a delivered shipment whose proof failed to attach, nor a proof of an outcome that was
 * refused. The database states the rule again ({@code tg_shipment_delivered_proof},
 * {@code tg_delivery_outcome_correction_proof}).</p>
 *
 * <p>Where the files go: a delivery, recorded or corrected to, keeps them as its proofs of delivery
 * ({@code shipment_pod_file}, the correction named on them when there is one); a correction to a failure keeps them
 * with itself ({@code delivery_outcome_correction_file}).</p>
 */
@Service
@Transactional
public class DeliveryOutcomeEvidence {

    /** At most this many files per outcome (decision 2026-12-04: "1 đến 5 file"). */
    static final int MOST = 5;

    private static final String DELIVERED = ShipmentStatus.DELIVERED.name();

    /** A file of an outcome as a shipment lists it; {@code correctionId} null for a proof kept without a correction. */
    public record EvidenceFile(UUID id, UUID correctionId, String fileName, String contentType, long sizeBytes,
                               UUID uploadedBy, String uploadedByName, Instant uploadedAt, boolean proofOfDelivery) {
    }

    /** A correction of the shipment's outcome by hand with the files that prove it, oldest first. */
    public record CorrectionRecord(UUID id, String fromStatus, String toStatus, String failureReason,
                                   String failureNote, String reason, UUID correctedBy, String correctedByName,
                                   Instant correctedAt, List<EvidenceFile> files, boolean cartonOutcomesChanged,
                                   int receivedBefore, int receivedAfter) {
    }

    private final Shipments shipments;
    private final ShipmentJpaRepository shipmentRows;
    private final ShipmentPodFileJpaRepository proofs;
    private final DeliveryOutcomeCorrectionJpaRepository corrections;
    private final DeliveryOutcomeCorrectionFileJpaRepository correctionFiles;
    private final FileTransfers transfers;
    private final StagedUploads staged;
    private final TransactionOperations tx;
    private final IdentityService identities;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    DeliveryOutcomeEvidence(Shipments shipments, ShipmentJpaRepository shipmentRows,
                            ShipmentPodFileJpaRepository proofs, DeliveryOutcomeCorrectionJpaRepository corrections,
                            DeliveryOutcomeCorrectionFileJpaRepository correctionFiles, FileTransfers transfers,
                            StagedUploads staged, TransactionOperations tx, IdentityService identities, Clock clock) {
        this.shipments = shipments;
        this.shipmentRows = shipmentRows;
        this.proofs = proofs;
        this.corrections = corrections;
        this.correctionFiles = correctionFiles;
        this.transfers = transfers;
        this.staged = staged;
        this.tx = tx;
        this.identities = identities;
        this.clock = clock;
    }

    /**
     * A slot to upload one file of an outcome straight to the object store, before the outcome is recorded: while the
     * shipment is out with the carrier, failed, or delivered (a correction of a delivery takes files too).
     *
     * @throws BusinessException {@code SHIPMENT_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE}; {@code SHIPMENT_STATE_CONFLICT}
     *         for a shipment that has not left, was cancelled or came back
     */
    @Transactional(readOnly = true)
    public UploadSlot beginUpload(UUID shipmentId, UploadSlotRequest request, UUID by) {
        return beginUpload(shipmentId, request, by, null);
    }

    /**
     * As {@link #beginUpload(UUID, UploadSlotRequest, UUID)}, the slot remembering what the file is for (a delivery
     * entered on the driver's behalf, P5: {@code delivery:<kind>}, checked by {@link DeliveryRecords}); null: anything.
     */
    @Transactional(readOnly = true)
    public UploadSlot beginUpload(UUID shipmentId, UploadSlotRequest request, UUID by, String purpose) {
        ShipmentJpaEntity shipment = requireShipment(shipmentId);
        ShipmentStatus status = shipment.getStatus();
        if (status != ShipmentStatus.HANDED_OVER && status != ShipmentStatus.DELIVERY_FAILED
                && status != ShipmentStatus.DELIVERED && status != ShipmentStatus.DELIVERED_WITH_EXCEPTIONS) {
            throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT, ("Shipment %s is %s: evidence of an "
                    + "outcome is uploaded once it left with the carrier (09 §4.3)").formatted(shipment.getCode(),
                    status));
        }
        return purpose == null ? staged.begin(FileCategory.DOCUMENT, by, request)
                : staged.begin(FileCategory.DOCUMENT, by, request, purpose);
    }

    /**
     * Records what the carrier reported (as {@link Shipments#recordOutcome}); DELIVERED takes 1 to {@value #MOST}
     * uploaded files, kept as the shipment's proofs of delivery, any other outcome none. The same files named again
     * answer with the shipment as it is, attaching nothing twice.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} (field {@code evidenceUploadIds}) for a delivery without
     *         files, with more than {@value #MOST}, with one named twice or not a PDF or an image, or for files with
     *         another outcome; as {@link Shipments#recordOutcome} otherwise
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Shipments.ShipmentDetail recordOutcome(UUID shipmentId, Shipments.Outcome outcome,
                                                  List<UUID> evidenceUploadIds, CurrentUser actor) {
        List<UUID> uploads = evidenceUploadIds == null ? List.of() : evidenceUploadIds;
        if (!DELIVERED.equals(normalized(outcome.outcome()))) {
            if (!uploads.isEmpty()) {
                throw invalid("only a delivery takes evidence files when it is recorded");
            }
            return tx.execute(status -> shipments.recordOutcome(shipmentId, outcome, actor));
        }
        requireEvidence(uploads);
        if (kept(shipmentId, uploads, actor.userId())) {
            return tx.execute(status -> shipments.get(shipmentId));
        }
        try (PreparedFiles prepared = prepare(uploads, actor.userId())) {
            return tx.execute(status -> {
                Shipments.ShipmentDetail detail = shipments.recordOutcome(shipmentId, outcome, actor);
                keepAsProofs(shipmentId, prepared, actor.userId(), null);
                return detail;
            });
        }
    }

    /**
     * Corrects an outcome (as {@link Shipments#correctOutcome}) with 1 to {@value #MOST} uploaded files, required in
     * both directions even when the shipment already keeps a proof of delivery. The path of before P6, DELIVERED ↔
     * DELIVERY_FAILED whole: the endpoint corrects through {@link OutcomeCorrections} since P6 (every direction, by
     * carton); this stays for the callers that still use it. Corrected to DELIVERED they are kept
     * as proofs of delivery naming the correction; to DELIVERY_FAILED, with the correction. A correction that changes
     * nothing (the shipment already has that outcome) keeps no file.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} (field {@code evidenceUploadIds}) as for a delivery; as
     *         {@link Shipments#correctOutcome} otherwise
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Shipments.ShipmentDetail correctOutcome(UUID shipmentId, Shipments.Correction correction,
                                                   List<UUID> evidenceUploadIds, CurrentUser actor) {
        List<UUID> uploads = evidenceUploadIds == null ? List.of() : evidenceUploadIds;
        requireEvidence(uploads);
        if (kept(shipmentId, uploads, actor.userId())) {
            return tx.execute(status -> shipments.get(shipmentId));
        }
        UUID correctionId = Identifiers.newId();
        Shipments.Correction named = new Shipments.Correction(correction.outcome(), correction.failureReason(),
                correction.note(), correction.reason(), correction.deliveredAt(), correctionId);
        try (PreparedFiles prepared = prepare(uploads, actor.userId())) {
            return tx.execute(status -> {
                Shipments.ShipmentDetail detail = shipments.correctOutcome(shipmentId, named, actor);
                corrections.findById(correctionId).ifPresent(made -> {
                    if (DELIVERED.equals(made.getToStatus())) {
                        keepAsProofs(shipmentId, prepared, actor.userId(), correctionId);
                    } else {
                        keepWithCorrection(correctionId, prepared, actor.userId());
                    }
                });
                return detail;
            });
        }
    }

    /** The shipment's corrections by hand with their files, oldest first; the files of each oldest first. */
    @Transactional(readOnly = true)
    public List<CorrectionRecord> corrections(UUID shipmentId) {
        requireShipment(shipmentId);
        List<DeliveryOutcomeCorrectionJpaEntity> made = corrections.findByShipmentIdOrderByCorrectedAtAscIdAsc(
                shipmentId);
        if (made.isEmpty()) {
            return List.of();
        }
        Set<UUID> ids = made.stream().map(DeliveryOutcomeCorrectionJpaEntity::getId).collect(Collectors.toSet());
        List<ShipmentPodFileJpaEntity> asProofs = proofs.findByShipmentIdOrderByUploadedAtAscIdAsc(shipmentId)
                .stream().filter(f -> f.getCorrectionId() != null && ids.contains(f.getCorrectionId())).toList();
        List<DeliveryOutcomeCorrectionFileJpaEntity> own = correctionFiles
                .findByCorrectionIdInOrderByUploadedAtAscIdAsc(ids);
        Set<UUID> people = new HashSet<>();
        made.forEach(c -> people.add(c.getCorrectedBy()));
        asProofs.forEach(f -> people.add(f.getUploadedBy()));
        own.forEach(f -> people.add(f.getUploadedBy()));
        people.remove(null);
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identities.displayNames(people);
        Map<UUID, List<EvidenceFile>> byCorrection = Stream.concat(
                        asProofs.stream().map(f -> new EvidenceFile(f.getId(), f.getCorrectionId(), f.getFileName(),
                                f.getContentType(), f.getSizeBytes(), f.getUploadedBy(), names.get(f.getUploadedBy()),
                                f.getUploadedAt(), true)),
                        own.stream().map(f -> new EvidenceFile(f.getId(), f.getCorrectionId(), f.getFileName(),
                                f.getContentType(), f.getSizeBytes(), f.getUploadedBy(), names.get(f.getUploadedBy()),
                                f.getUploadedAt(), false)))
                .collect(Collectors.groupingBy(EvidenceFile::correctionId));
        List<CorrectionRecord> out = new ArrayList<>(made.size());
        for (DeliveryOutcomeCorrectionJpaEntity c : made) {
            out.add(new CorrectionRecord(c.getId(), c.getFromStatus(), c.getToStatus(), c.getFailureReason(),
                    c.getFailureNote(), c.getReason(), c.getCorrectedBy(), names.get(c.getCorrectedBy()),
                    c.getCorrectedAt(), byCorrection.getOrDefault(c.getId(), List.of()), c.isCartonOutcomesChanged(),
                    c.getReceivedBefore(), c.getReceivedAfter()));
        }
        return out;
    }

    /** A link saving a file kept with a correction to a failure under its name; audited, as a POD's is. */
    @Transactional(readOnly = true)
    @Auditable(action = AuditAction.EXPORT, resourceType = "delivery-outcome-correction-file", resourceId = "#fileId",
            details = "{shipmentId: #shipmentId, correctionId: #correctionId}")
    public DownloadLink downloadLink(UUID shipmentId, UUID correctionId, UUID fileId) {
        requireShipment(shipmentId);
        DeliveryOutcomeCorrectionJpaEntity correction = corrections.findById(correctionId)
                .filter(c -> c.getShipmentId().equals(shipmentId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No correction " + correctionId));
        DeliveryOutcomeCorrectionFileJpaEntity file = correctionFiles.findByIdAndCorrectionId(fileId,
                        correction.getId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No file " + fileId));
        return transfers.downloadLink(file.getStorageKey(), file.getFileName());
    }

    /** 1 to {@value #MOST} distinct uploads: a missing id, a repeat or too many is the caller's to fix. */
    static void requireEvidence(List<UUID> uploads) {
        if (uploads.isEmpty()) {
            throw invalid("at least one PDF or image proving the outcome (09 §4.3)");
        }
        if (uploads.size() > MOST) {
            throw invalid("at most " + MOST + " files");
        }
        if (uploads.stream().anyMatch(Objects::isNull) || new HashSet<>(uploads).size() != uploads.size()) {
            throw invalid("each upload once");
        }
    }

    /**
     * Whether these uploads were already kept with this shipment's outcome: a request sent again after it committed is
     * answered from what it made, as attaching one proof is ({@link ShipmentPodFiles#attach}).
     */
    private boolean kept(UUID shipmentId, List<UUID> uploads, UUID by) {
        return staged.keyOf(FileCategory.DOCUMENT, by, uploads.getFirst())
                .map(key -> Boolean.TRUE.equals(tx.execute(status -> {
                    requireShipment(shipmentId);
                    return proofs.findByStorageKeyAndShipmentId(key, shipmentId).isPresent()
                            || correctionFiles.findFirstByStorageKey(key)
                                    .flatMap(f -> corrections.findById(f.getCorrectionId()))
                                    .filter(c -> c.getShipmentId().equals(shipmentId)).isPresent();
                })))
                .orElse(false);
    }

    private PreparedFiles prepare(List<UUID> uploads, UUID by) {
        PreparedFiles prepared = IncomingFiles.uploaded(by, uploads).prepare(FileCategory.DOCUMENT, transfers, staged);
        try {
            prepared.files().forEach(f -> requireProofType(f.file()));
            return prepared;
        } catch (RuntimeException ex) {
            prepared.close();
            throw ex;
        }
    }

    private void keepAsProofs(UUID shipmentId, PreparedFiles prepared, UUID by, UUID correctionId) {
        Instant at = clock.instant();
        for (PreparedFiles.PreparedFile f : prepared.files()) {
            StoredFile stored = f.file();
            proofs.save(new ShipmentPodFileJpaEntity(Identifiers.newId(), shipmentId, stored.key(),
                    stored.originalName(), stored.contentType(), stored.sizeBytes(), by, at, correctionId));
        }
        proofs.flush();
        prepared.adopt();
    }

    private void keepWithCorrection(UUID correctionId, PreparedFiles prepared, UUID by) {
        Instant at = clock.instant();
        for (PreparedFiles.PreparedFile f : prepared.files()) {
            StoredFile stored = f.file();
            correctionFiles.save(new DeliveryOutcomeCorrectionFileJpaEntity(Identifiers.newId(), correctionId,
                    stored.key(), stored.originalName(), stored.contentType(), stored.sizeBytes(), by, at));
        }
        correctionFiles.flush();
        prepared.adopt();
    }

    /** The documents category also takes Word and Excel; evidence of a delivery is a PDF or a photo. */
    private static void requireProofType(StoredFile stored) {
        String type = stored.contentType();
        if (!"application/pdf".equals(type) && (type == null || !type.startsWith("image/"))) {
            throw invalid("a PDF or an image, not " + type);
        }
    }

    private ShipmentJpaEntity requireShipment(UUID shipmentId) {
        ShipmentJpaEntity shipment = shipmentRows.findById(shipmentId)
                .orElseThrow(() -> new BusinessException(ErrorCode.SHIPMENT_NOT_FOUND));
        WarehouseScope.requireWarehouse(shipment.getWarehouseId());
        return shipment;
    }

    private static String normalized(String outcome) {
        return outcome == null ? "" : outcome.strip().toUpperCase(Locale.ROOT);
    }

    private static BusinessException invalid(String rule) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, "Evidence of the outcome: " + rule,
                List.of(FieldError.of("evidenceUploadIds", rule)));
    }
}
