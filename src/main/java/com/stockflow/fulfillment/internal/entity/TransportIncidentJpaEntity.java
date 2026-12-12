package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/**
 * A carton lost or damaged on the way (table {@code fulfillment.transport_incident}; kltn-docs 09 §4.3 step 9, BR-53):
 * only a record - the trip, its vehicle and driver, the shipment if any, the cartons
 * ({@code fulfillment.transport_incident_package}, written once with it), the type and cause. Cancelled with a reason,
 * once (P6/P7), never deleted.
 */
@Entity
@Table(name = "transport_incident", schema = "fulfillment")
public class TransportIncidentJpaEntity extends BaseEntity {

    @Column(name = "load_id", nullable = false, updatable = false) private UUID loadId;
    @Column(name = "vehicle_id", updatable = false) private UUID vehicleId;
    @Column(name = "driver_user_id", updatable = false) private UUID driverUserId;
    @Column(name = "shipment_id", updatable = false) private UUID shipmentId;
    @Column(name = "delivery_record_id", updatable = false) private UUID deliveryRecordId;
    @Column(name = "type", nullable = false, length = 16, updatable = false) private String type;
    @Column(name = "cause", nullable = false, length = 1000, updatable = false) private String cause;
    @Column(name = "recorded_by", nullable = false, updatable = false) private UUID recordedBy;
    @Column(name = "recorded_at", nullable = false, updatable = false) private Instant recordedAt;
    @Column(name = "entered_by_manager", nullable = false, updatable = false) private boolean enteredByManager;
    @Column(name = "cancelled_at") private Instant cancelledAt;
    @Column(name = "cancelled_by") private UUID cancelledBy;
    @Column(name = "cancel_reason", length = 500) private String cancelReason;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "transport_incident_package", schema = "fulfillment",
            joinColumns = @JoinColumn(name = "incident_id"))
    // Hibernate wants the element column and the collection's join column with the same insertable / updatable
    // attributes; the rows are replaced whole (Part 6) and the table's own rules guard them.
    @Column(name = "package_id", nullable = false)
    private Set<UUID> packageIds = new LinkedHashSet<>();

    protected TransportIncidentJpaEntity() {
    }

    @SuppressWarnings("java:S107")
    public TransportIncidentJpaEntity(UUID id, UUID loadId, UUID vehicleId, UUID driverUserId, UUID shipmentId,
                                      UUID deliveryRecordId, String type, String cause, Set<UUID> packageIds,
                                      UUID recordedBy, Instant recordedAt, boolean enteredByManager) {
        super(id);
        this.loadId = loadId;
        this.vehicleId = vehicleId;
        this.driverUserId = driverUserId;
        this.shipmentId = shipmentId;
        this.deliveryRecordId = deliveryRecordId;
        this.type = type;
        this.cause = cause;
        this.packageIds = new LinkedHashSet<>(packageIds);
        this.recordedBy = recordedBy;
        this.recordedAt = recordedAt;
        this.enteredByManager = enteredByManager;
    }

    /** P6: cancelled by the warehouse manager with a reason, once ({@code tg_transport_incident_check}). */
    public void cancel(String reason, UUID by, Instant at) {
        this.cancelledAt = at;
        this.cancelledBy = by;
        this.cancelReason = reason;
    }

    public UUID getLoadId() { return loadId; }
    public UUID getVehicleId() { return vehicleId; }
    public UUID getDriverUserId() { return driverUserId; }
    public UUID getShipmentId() { return shipmentId; }
    public UUID getDeliveryRecordId() { return deliveryRecordId; }
    public String getType() { return type; }
    public String getCause() { return cause; }
    public UUID getRecordedBy() { return recordedBy; }
    public Instant getRecordedAt() { return recordedAt; }
    public boolean isEnteredByManager() { return enteredByManager; }
    public Instant getCancelledAt() { return cancelledAt; }
    public UUID getCancelledBy() { return cancelledBy; }
    public String getCancelReason() { return cancelReason; }
    public Set<UUID> getPackageIds() { return Set.copyOf(packageIds); }
}
