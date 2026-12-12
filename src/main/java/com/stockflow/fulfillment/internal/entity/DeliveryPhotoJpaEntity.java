package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * A photo of a delivery besides its proofs of delivery (table {@code fulfillment.delivery_photo}; kltn-docs 09 §4.3,
 * BR-28, BR-52, BR-53): FAILURE_EVIDENCE of a failed delivery, REFUSAL of a refused carton, INCIDENT of a transport
 * incident - naming exactly the row its kind is about. Staff only; never changed.
 */
@Entity
@Table(name = "delivery_photo", schema = "fulfillment")
public class DeliveryPhotoJpaEntity extends BaseEntity {

    /** What a photo is of. */
    public enum Kind { FAILURE_EVIDENCE, REFUSAL, INCIDENT }

    @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
    @Column(name = "kind", nullable = false, length = 24, updatable = false) private Kind kind;
    @Column(name = "delivery_record_id", updatable = false) private UUID deliveryRecordId;
    @Column(name = "carton_outcome_id", updatable = false) private UUID cartonOutcomeId;
    @Column(name = "incident_id", updatable = false) private UUID incidentId;
    @Column(name = "storage_key", nullable = false, length = 512, updatable = false) private String storageKey;
    @Column(name = "file_name", nullable = false, length = 255, updatable = false) private String fileName;
    @Column(name = "content_type", nullable = false, length = 100, updatable = false) private String contentType;
    @Column(name = "size_bytes", nullable = false, updatable = false) private long sizeBytes;
    @Column(name = "uploaded_by", nullable = false, updatable = false) private UUID uploadedBy;
    @Column(name = "uploaded_at", nullable = false, updatable = false) private Instant uploadedAt;

    protected DeliveryPhotoJpaEntity() {
    }

    @SuppressWarnings("java:S107")
    public DeliveryPhotoJpaEntity(UUID id, Kind kind, UUID ownerId, String storageKey, String fileName,
                                  String contentType, long sizeBytes, UUID uploadedBy, Instant uploadedAt) {
        super(id);
        this.kind = kind;
        switch (kind) {
            case FAILURE_EVIDENCE -> this.deliveryRecordId = ownerId;
            case REFUSAL -> this.cartonOutcomeId = ownerId;
            case INCIDENT -> this.incidentId = ownerId;
        }
        this.storageKey = storageKey;
        this.fileName = fileName;
        this.contentType = contentType;
        this.sizeBytes = sizeBytes;
        this.uploadedBy = uploadedBy;
        this.uploadedAt = uploadedAt;
    }

    public Kind getKind() { return kind; }
    public UUID getDeliveryRecordId() { return deliveryRecordId; }
    public UUID getCartonOutcomeId() { return cartonOutcomeId; }
    public UUID getIncidentId() { return incidentId; }
    public String getStorageKey() { return storageKey; }
    public String getFileName() { return fileName; }
    public String getContentType() { return contentType; }
    public long getSizeBytes() { return sizeBytes; }
    public UUID getUploadedBy() { return uploadedBy; }
    public Instant getUploadedAt() { return uploadedAt; }
}
