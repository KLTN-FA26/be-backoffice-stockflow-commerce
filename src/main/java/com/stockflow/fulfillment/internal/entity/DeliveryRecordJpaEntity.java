package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * What the driver recorded at the delivery point (table {@code fulfillment.delivery_record}; kltn-docs 09 §4.3, BR-50):
 * once per shipment, never changed - a wrong record is corrected by the warehouse manager later (P6).
 */
@Entity
@Table(name = "delivery_record", schema = "fulfillment")
public class DeliveryRecordJpaEntity extends BaseEntity {

    @Column(name = "shipment_id", nullable = false, updatable = false) private UUID shipmentId;
    @Column(name = "load_id", updatable = false) private UUID loadId;
    @Column(name = "arrived_milestone_id", updatable = false) private UUID arrivedMilestoneId;
    @Column(name = "result", nullable = false, length = 32, updatable = false) private String result;
    @Column(name = "failure_reason", length = 24, updatable = false) private String failureReason;
    @Column(name = "failure_note", length = 500, updatable = false) private String failureNote;
    @Column(name = "receipt_reservation", length = 1000, updatable = false) private String receiptReservation;
    @Column(name = "delivered_on", updatable = false) private LocalDate deliveredOn;
    @Column(name = "recorded_by", updatable = false) private UUID recordedBy;
    @Column(name = "recorded_at", nullable = false, updatable = false) private Instant recordedAt;
    @Column(name = "entered_on_behalf", nullable = false, updatable = false) private boolean enteredOnBehalf;
    @Column(name = "on_behalf_note", length = 500, updatable = false) private String onBehalfNote;

    protected DeliveryRecordJpaEntity() {
    }

    @SuppressWarnings("java:S107")
    public DeliveryRecordJpaEntity(UUID id, UUID shipmentId, UUID loadId, UUID arrivedMilestoneId, String result,
                                   String failureReason, String failureNote, String receiptReservation,
                                   LocalDate deliveredOn, UUID recordedBy, Instant recordedAt, boolean enteredOnBehalf,
                                   String onBehalfNote) {
        super(id);
        this.shipmentId = shipmentId;
        this.loadId = loadId;
        this.arrivedMilestoneId = arrivedMilestoneId;
        this.result = result;
        this.failureReason = failureReason;
        this.failureNote = failureNote;
        this.receiptReservation = receiptReservation;
        this.deliveredOn = deliveredOn;
        this.recordedBy = recordedBy;
        this.recordedAt = recordedAt;
        this.enteredOnBehalf = enteredOnBehalf;
        this.onBehalfNote = onBehalfNote;
    }

    public UUID getShipmentId() { return shipmentId; }
    public UUID getLoadId() { return loadId; }
    public UUID getArrivedMilestoneId() { return arrivedMilestoneId; }
    public String getResult() { return result; }
    public String getFailureReason() { return failureReason; }
    public String getFailureNote() { return failureNote; }
    public String getReceiptReservation() { return receiptReservation; }
    public LocalDate getDeliveredOn() { return deliveredOn; }
    public UUID getRecordedBy() { return recordedBy; }
    public Instant getRecordedAt() { return recordedAt; }
    public boolean isEnteredOnBehalf() { return enteredOnBehalf; }
    public String getOnBehalfNote() { return onBehalfNote; }
}
