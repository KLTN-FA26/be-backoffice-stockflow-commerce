package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * Evidence of a delivery corrected to a failure (table {@code fulfillment.delivery_outcome_correction_file}; kltn-docs
 * 09 §4.3 step 5, decision 2026-12-04): a PDF or a photo, staff only, never changed. A correction to DELIVERED keeps
 * its files as proofs of delivery instead ({@link ShipmentPodFileJpaEntity#getCorrectionId()}).
 */
@Entity
@Table(name = "delivery_outcome_correction_file", schema = "fulfillment")
public class DeliveryOutcomeCorrectionFileJpaEntity extends BaseEntity {

    @Column(name = "correction_id", nullable = false, updatable = false) private UUID correctionId;
    @Column(name = "storage_key", nullable = false, length = 512, updatable = false) private String storageKey;
    @Column(name = "file_name", nullable = false, length = 255, updatable = false) private String fileName;
    @Column(name = "content_type", nullable = false, length = 100, updatable = false) private String contentType;
    @Column(name = "size_bytes", nullable = false, updatable = false) private long sizeBytes;
    @Column(name = "uploaded_by", nullable = false, updatable = false) private UUID uploadedBy;
    @Column(name = "uploaded_at", nullable = false, updatable = false) private Instant uploadedAt;

    protected DeliveryOutcomeCorrectionFileJpaEntity() {
    }

    public DeliveryOutcomeCorrectionFileJpaEntity(UUID id, UUID correctionId, String storageKey, String fileName,
                                                  String contentType, long sizeBytes, UUID uploadedBy,
                                                  Instant uploadedAt) {
        super(id);
        this.correctionId = correctionId;
        this.storageKey = storageKey;
        this.fileName = fileName;
        this.contentType = contentType;
        this.sizeBytes = sizeBytes;
        this.uploadedBy = uploadedBy;
        this.uploadedAt = uploadedAt;
    }

    public UUID getCorrectionId() { return correctionId; }
    public String getStorageKey() { return storageKey; }
    public String getFileName() { return fileName; }
    public String getContentType() { return contentType; }
    public long getSizeBytes() { return sizeBytes; }
    public UUID getUploadedBy() { return uploadedBy; }
    public Instant getUploadedAt() { return uploadedAt; }
}
