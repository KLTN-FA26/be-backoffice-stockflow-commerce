package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * What became of one carton at the delivery point (table {@code fulfillment.shipment_carton_outcome}; kltn-docs 09
 * §4.3 steps 2, 4, 5, BR-52): RECEIVED, REFUSED with its criterion, or MISSING. Written once; superseded by a
 * correction (P6), never rewritten.
 */
@Entity
@Table(name = "shipment_carton_outcome", schema = "fulfillment")
public class ShipmentCartonOutcomeJpaEntity extends BaseEntity {

    @Column(name = "shipment_id", nullable = false, updatable = false) private UUID shipmentId;
    @Column(name = "package_id", nullable = false, updatable = false) private UUID packageId;
    @Column(name = "delivery_record_id", updatable = false) private UUID deliveryRecordId;
    @Column(name = "correction_id", updatable = false) private UUID correctionId;
    @Column(name = "outcome", nullable = false, length = 16, updatable = false) private String outcome;
    @Column(name = "refusal_reason", length = 16, updatable = false) private String refusalReason;
    @Column(name = "note", length = 500, updatable = false) private String note;
    @Column(name = "recorded_by", nullable = false, updatable = false) private UUID recordedBy;
    @Column(name = "recorded_at", nullable = false, updatable = false) private Instant recordedAt;
    @Column(name = "superseded_at") private Instant supersededAt;

    protected ShipmentCartonOutcomeJpaEntity() {
    }

    @SuppressWarnings("java:S107")
    public ShipmentCartonOutcomeJpaEntity(UUID id, UUID shipmentId, UUID packageId, UUID deliveryRecordId,
                                          String outcome, String refusalReason, String note, UUID recordedBy,
                                          Instant recordedAt) {
        super(id);
        this.shipmentId = shipmentId;
        this.packageId = packageId;
        this.deliveryRecordId = deliveryRecordId;
        this.outcome = outcome;
        this.refusalReason = refusalReason;
        this.note = note;
        this.recordedBy = recordedBy;
        this.recordedAt = recordedAt;
    }

    /** P6: a carton's outcome written by the warehouse manager's correction {@code correctionId}. */
    @SuppressWarnings("java:S107")
    public static ShipmentCartonOutcomeJpaEntity ofCorrection(UUID id, UUID shipmentId, UUID packageId,
                                                              UUID correctionId, String outcome, String refusalReason,
                                                              String note, UUID recordedBy, Instant recordedAt) {
        ShipmentCartonOutcomeJpaEntity row = new ShipmentCartonOutcomeJpaEntity(id, shipmentId, packageId, null,
                outcome, refusalReason, note, recordedBy, recordedAt);
        row.correctionId = correctionId;
        return row;
    }

    /** P6: no longer in force - a correction wrote the carton's set again ({@code tg_shipment_carton_outcome_check}: once). */
    public void supersede(Instant at) {
        if (supersededAt == null) {
            supersededAt = at;
        }
    }

    public UUID getShipmentId() { return shipmentId; }
    public UUID getPackageId() { return packageId; }
    public UUID getDeliveryRecordId() { return deliveryRecordId; }
    public UUID getCorrectionId() { return correctionId; }
    public String getOutcome() { return outcome; }
    public String getRefusalReason() { return refusalReason; }
    public String getNote() { return note; }
    public UUID getRecordedBy() { return recordedBy; }
    public Instant getRecordedAt() { return recordedAt; }
    public Instant getSupersededAt() { return supersededAt; }
}
