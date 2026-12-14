package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * A milestone of a trip's journey (table {@code fulfillment.tracking_milestone}; kltn-docs 09 §4.5, BR-51): DEPARTED and
 * RETURNED once per trip, ARRIVED once per shipment ({@code shipmentId}), tapped by the trip's driver on the app or by
 * the warehouse manager on the driver's behalf ({@code enteredOnBehalf}, with {@code note}, GT-16). Its time is
 * {@code recordedAt}, the moment it was tapped. Append-only; it never moves a shipment or an order.
 *
 * <p>PICKED_UP and IN_TRANSIT are the milestones of before (02/12/2026, BR-36): typed from what a carrier said, at
 * {@code carrierReportedAt}; read-only ({@code tg_tracking_milestone_journey}). {@code recordedBy} is null only on the
 * rows the carrier's webhook wrote before that.</p>
 */
@Entity
@Table(name = "tracking_milestone", schema = "fulfillment")
public class TrackingMilestoneJpaEntity extends BaseEntity {

    @Column(name = "load_id", nullable = false, updatable = false) private UUID loadId;
    @Column(name = "milestone", nullable = false, length = 16, updatable = false) private String milestone;
    @Column(name = "shipment_id", updatable = false) private UUID shipmentId;
    @Column(name = "carrier_reported_at", updatable = false) private Instant carrierReportedAt;
    @Column(name = "recorded_by", updatable = false) private UUID recordedBy;
    @Column(name = "recorded_at", nullable = false, updatable = false) private Instant recordedAt;
    @Column(name = "entered_on_behalf", nullable = false, updatable = false) private boolean enteredOnBehalf;
    @Column(name = "note", length = 500, updatable = false) private String note;

    protected TrackingMilestoneJpaEntity() {
    }

    /**
     * A milestone of the journey tapped now: by the driver, or by the warehouse manager on the driver's behalf with why.
     *
     * @param shipmentId ARRIVED only
     */
    public TrackingMilestoneJpaEntity(UUID id, UUID loadId, String milestone, UUID shipmentId, UUID recordedBy,
                                      Instant recordedAt, boolean enteredOnBehalf, String note) {
        super(id);
        this.loadId = loadId;
        this.milestone = milestone;
        this.shipmentId = shipmentId;
        this.recordedBy = recordedBy;
        this.recordedAt = recordedAt;
        this.enteredOnBehalf = enteredOnBehalf;
        this.note = note;
    }

    public UUID getLoadId() { return loadId; }
    public String getMilestone() { return milestone; }
    public UUID getShipmentId() { return shipmentId; }
    public Instant getCarrierReportedAt() { return carrierReportedAt; }
    public UUID getRecordedBy() { return recordedBy; }
    public Instant getRecordedAt() { return recordedAt; }
    public boolean isEnteredOnBehalf() { return enteredOnBehalf; }
    public String getNote() { return note; }

    /** When it happened: the carrier's time on a milestone of before, the moment it was tapped on the driver's. */
    public Instant happenedAt() {
        return carrierReportedAt != null ? carrierReportedAt : recordedAt;
    }
}
