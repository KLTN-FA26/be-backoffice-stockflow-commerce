package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * One assignment or unassignment of a trip's vehicle and driver (table {@code fulfillment.load_assignment}; kltn-docs 09
 * BR-49, XR-2): append-only, every column insert-only ({@code trg_load_assignment_append_only}).
 */
@Entity
@Table(name = "load_assignment", schema = "fulfillment")
public class LoadAssignmentJpaEntity extends BaseEntity {

    @Column(name = "load_id", nullable = false, updatable = false) private UUID loadId;
    @Enumerated(EnumType.STRING)
    @Column(name = "action", nullable = false, updatable = false, length = 16)
    private DispatchLoad.AssignmentAction action;
    @Column(name = "vehicle_id", updatable = false) private UUID vehicleId;
    @Column(name = "driver_user_id", updatable = false) private UUID driverUserId;
    @Column(name = "vehicle_plate", length = 20, updatable = false) private String vehiclePlate;
    @Column(name = "driver_name", length = 120, updatable = false) private String driverName;
    @Column(name = "driver_phone", length = 32, updatable = false) private String driverPhone;
    @Column(name = "note", length = 500, updatable = false) private String note;
    @Column(name = "reason", length = 500, updatable = false) private String reason;
    @Column(name = "acted_by", nullable = false, updatable = false) private UUID actedBy;
    @Column(name = "acted_at", nullable = false, updatable = false) private Instant actedAt;

    protected LoadAssignmentJpaEntity() {
    }

    public LoadAssignmentJpaEntity(UUID id, UUID loadId, DispatchLoad.AssignmentChange change) {
        super(id);
        this.loadId = loadId;
        this.action = change.action();
        this.vehicleId = change.vehicleId();
        this.driverUserId = change.driverUserId();
        this.vehiclePlate = change.vehiclePlate();
        this.driverName = change.driverName();
        this.driverPhone = change.driverPhone();
        this.note = change.note();
        this.reason = change.reason();
        this.actedBy = change.actedBy();
        this.actedAt = change.actedAt();
    }

    public UUID getLoadId() { return loadId; }
    public DispatchLoad.AssignmentAction getAction() { return action; }
    public UUID getVehicleId() { return vehicleId; }
    public UUID getDriverUserId() { return driverUserId; }
    public String getVehiclePlate() { return vehiclePlate; }
    public String getDriverName() { return driverName; }
    public String getDriverPhone() { return driverPhone; }
    public String getNote() { return note; }
    public String getReason() { return reason; }
    public UUID getActedBy() { return actedBy; }
    public Instant getActedAt() { return actedAt; }
}
