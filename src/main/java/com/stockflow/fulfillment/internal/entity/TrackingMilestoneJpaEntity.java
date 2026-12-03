package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * A milestone of a vehicle's journey (table {@code fulfillment.tracking_milestone}; kltn-docs 09 §4.5, decision
 * 2026-12-02): picked up or on its way, as the carrier told the warehouse outside the system, typed by the warehouse
 * manager. One of each per load ({@code uk_tracking_milestone}); append-only. It never moves a shipment or an order.
 * {@code recordedBy} is null only on the rows the carrier's webhook wrote before the integration was removed.
 */
@Entity
@Table(name = "tracking_milestone", schema = "fulfillment")
public class TrackingMilestoneJpaEntity extends BaseEntity {

    @Column(name = "load_id", nullable = false, updatable = false) private UUID loadId;
    @Column(name = "milestone", nullable = false, length = 16, updatable = false) private String milestone;
    @Column(name = "carrier_reported_at", nullable = false, updatable = false) private Instant carrierReportedAt;
    @Column(name = "recorded_by", updatable = false) private UUID recordedBy;
    @Column(name = "recorded_at", nullable = false, updatable = false) private Instant recordedAt;

    protected TrackingMilestoneJpaEntity() {
    }

    public TrackingMilestoneJpaEntity(UUID id, UUID loadId, String milestone, Instant carrierReportedAt,
                                      UUID recordedBy, Instant recordedAt) {
        super(id);
        this.loadId = loadId;
        this.milestone = milestone;
        this.carrierReportedAt = carrierReportedAt;
        this.recordedBy = recordedBy;
        this.recordedAt = recordedAt;
    }

    public UUID getLoadId() { return loadId; }
    public String getMilestone() { return milestone; }
    public Instant getCarrierReportedAt() { return carrierReportedAt; }
    public UUID getRecordedBy() { return recordedBy; }
    public Instant getRecordedAt() { return recordedAt; }
}
