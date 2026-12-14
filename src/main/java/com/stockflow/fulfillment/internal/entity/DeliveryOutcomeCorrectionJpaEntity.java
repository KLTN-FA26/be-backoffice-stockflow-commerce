package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * A shipment's delivery result corrected by the warehouse manager (table {@code fulfillment.delivery_outcome_correction};
 * kltn-docs 09 §4.3 steps 5 and 10, §5.1, E17; P6): from what, to what, why, who, when - and, since P6, whether the
 * cartons changed and the cartons received before and after.
 * Append-only. A shipment with one takes no carrier report for its outcome any more (the error list does).
 *
 * <p>{@code undoneDeliveredAt} (audit r3 EINV-1): on a correction of a delivery to a failure, when that delivery had
 * happened - the shipment's outcome time it undid. A correction back to delivered with no time given is dated by it:
 * the delivery the carrier reported was right after all, and the day it happened decides whether its issued invoice
 * stands for it again or a new original is drawn up for another day's delivery ({@code EInvoiceDrafts}
 * redeliveredOnAnotherDay). Null on a correction back to delivered, and on corrections from before the column whose
 * delivery the timeline did not show.</p>
 */
@Entity
@Table(name = "delivery_outcome_correction", schema = "fulfillment")
public class DeliveryOutcomeCorrectionJpaEntity extends BaseEntity {

    @Column(name = "shipment_id", nullable = false, updatable = false) private UUID shipmentId;
    @Column(name = "from_status", nullable = false, length = 32, updatable = false) private String fromStatus;
    @Column(name = "to_status", nullable = false, length = 32, updatable = false) private String toStatus;
    @Column(name = "failure_reason", length = 32, updatable = false) private String failureReason;
    @Column(name = "failure_note", length = 1000, updatable = false) private String failureNote;
    @Column(name = "reason", nullable = false, length = 500, updatable = false) private String reason;
    @Column(name = "corrected_by", nullable = false, updatable = false) private UUID correctedBy;
    @Column(name = "corrected_at", nullable = false, updatable = false) private Instant correctedAt;
    @Column(name = "undone_delivered_at", updatable = false) private Instant undoneDeliveredAt;
    /** P6: the carton rows in force changed with it (a new set naming it, the old one superseded). */
    @Column(name = "carton_outcomes_changed", nullable = false, updatable = false) private boolean cartonOutcomesChanged;
    /** P6: the cartons the customer received before it and after it (what the invoice follows, 21 §4.4). */
    @Column(name = "received_before", nullable = false, updatable = false) private int receivedBefore;
    @Column(name = "received_after", nullable = false, updatable = false) private int receivedAfter;

    protected DeliveryOutcomeCorrectionJpaEntity() {
    }

    @SuppressWarnings("java:S107")
    public DeliveryOutcomeCorrectionJpaEntity(UUID id, UUID shipmentId, String fromStatus, String toStatus,
                                              String failureReason, String failureNote, String reason,
                                              UUID correctedBy, Instant correctedAt, Instant undoneDeliveredAt,
                                              boolean cartonOutcomesChanged, int receivedBefore, int receivedAfter) {
        this(id, shipmentId, fromStatus, toStatus, failureReason, failureNote, reason, correctedBy, correctedAt,
                undoneDeliveredAt);
        this.cartonOutcomesChanged = cartonOutcomesChanged;
        this.receivedBefore = receivedBefore;
        this.receivedAfter = receivedAfter;
    }

    /** A correction of a whole delivery to a failure or back, which changes no carton row: what was received is counted by the caller. */
    @SuppressWarnings("java:S107")
    public DeliveryOutcomeCorrectionJpaEntity(UUID id, UUID shipmentId, String fromStatus, String toStatus,
                                              String failureReason, String failureNote, String reason,
                                              UUID correctedBy, Instant correctedAt, Instant undoneDeliveredAt) {
        super(id);
        this.shipmentId = shipmentId;
        this.fromStatus = fromStatus;
        this.toStatus = toStatus;
        this.failureReason = failureReason;
        this.failureNote = failureNote;
        this.reason = reason;
        this.correctedBy = correctedBy;
        this.correctedAt = correctedAt;
        this.undoneDeliveredAt = undoneDeliveredAt;
    }

    public UUID getShipmentId() { return shipmentId; }
    public String getFromStatus() { return fromStatus; }
    public String getToStatus() { return toStatus; }
    public String getFailureReason() { return failureReason; }
    public String getFailureNote() { return failureNote; }
    public String getReason() { return reason; }
    public UUID getCorrectedBy() { return correctedBy; }
    public Instant getCorrectedAt() { return correctedAt; }
    public Instant getUndoneDeliveredAt() { return undoneDeliveredAt; }
    public boolean isCartonOutcomesChanged() { return cartonOutcomesChanged; }
    public int getReceivedBefore() { return receivedBefore; }
    public int getReceivedAfter() { return receivedAfter; }
}
