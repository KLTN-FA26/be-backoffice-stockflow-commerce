package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * A proof of delivery kept with a shipment (table {@code fulfillment.shipment_pod_file}; kltn-docs 09 §4.3 step 2,
 * BR-28: required with every delivery a person records or corrects to since 2026-12-04, E16 closed; customers never
 * see it). In the {@code documents} category.
 */
@Entity
@Table(name = "shipment_pod_file", schema = "fulfillment")
public class ShipmentPodFileJpaEntity extends BaseEntity {

    @Column(name = "shipment_id", nullable = false, updatable = false) private UUID shipmentId;
    @Column(name = "storage_key", nullable = false, length = 512, updatable = false) private String storageKey;
    @Column(name = "file_name", nullable = false, length = 255, updatable = false) private String fileName;
    @Column(name = "content_type", nullable = false, length = 100, updatable = false) private String contentType;
    @Column(name = "size_bytes", nullable = false, updatable = false) private long sizeBytes;
    /** Who uploaded it; null only for a file the carrier's webhook sent before 2026-12-02 (history). */
    @Column(name = "uploaded_by", updatable = false) private UUID uploadedBy;
    @Column(name = "uploaded_at", nullable = false, updatable = false) private Instant uploadedAt;
    /** The correction to DELIVERED this file is the evidence of (09 §4.3 step 5); null for any other proof. */
    @Column(name = "correction_id", updatable = false) private UUID correctionId;
    /** The delivery record this file proves (P5); null on a correction's proof, or one kept before records existed. */
    @Column(name = "delivery_record_id", updatable = false) private UUID deliveryRecordId;

    protected ShipmentPodFileJpaEntity() {
    }

    public ShipmentPodFileJpaEntity(UUID id, UUID shipmentId, String storageKey, String fileName, String contentType,
                                    long sizeBytes, UUID uploadedBy, Instant uploadedAt) {
        this(id, shipmentId, storageKey, fileName, contentType, sizeBytes, uploadedBy, uploadedAt, null);
    }

    public ShipmentPodFileJpaEntity(UUID id, UUID shipmentId, String storageKey, String fileName, String contentType,
                                    long sizeBytes, UUID uploadedBy, Instant uploadedAt, UUID correctionId) {
        super(id);
        this.correctionId = correctionId;
        this.shipmentId = shipmentId;
        this.storageKey = storageKey;
        this.fileName = fileName;
        this.contentType = contentType;
        this.sizeBytes = sizeBytes;
        this.uploadedBy = uploadedBy;
        this.uploadedAt = uploadedAt;
    }

    public UUID getShipmentId() { return shipmentId; }
    public String getStorageKey() { return storageKey; }
    public String getFileName() { return fileName; }
    public String getContentType() { return contentType; }
    public long getSizeBytes() { return sizeBytes; }
    public UUID getUploadedBy() { return uploadedBy; }
    public Instant getUploadedAt() { return uploadedAt; }
    public UUID getCorrectionId() { return correctionId; }
    public UUID getDeliveryRecordId() { return deliveryRecordId; }

    /** A proof kept with the delivery record it proves (09 §4.3 step 3, BR-28). */
    public ShipmentPodFileJpaEntity ofRecord(UUID recordId) {
        this.deliveryRecordId = recordId;
        return this;
    }
}
