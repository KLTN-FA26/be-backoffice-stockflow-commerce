package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.UUID;

/**
 * One change of a vehicle, kept for good (table {@code fulfillment.vehicle_change}; kltn-docs 09 BR-48 "lưu nhật ký
 * sửa"): the vehicle as it stood after the change, and on a transfer ({@code TRANSFERRED}) the warehouse it left and
 * why ({@code ck_vehicle_change_transfer}). Written once, never changed. Who changed it is {@code created_by} (the
 * username, as every row has it) and {@code changedByUserId}.
 */
@Entity
@Table(name = "vehicle_change", schema = "fulfillment")
public class VehicleChangeJpaEntity extends BaseEntity {

    @Column(name = "vehicle_id", nullable = false, updatable = false)
    private UUID vehicleId;

    @Column(name = "kind", nullable = false, length = 16, updatable = false)
    private String kind;

    @Column(name = "plate", nullable = false, length = 20, updatable = false)
    private String plate;

    @Column(name = "vehicle_type_id", nullable = false, updatable = false)
    private UUID vehicleTypeId;

    @Column(name = "warehouse_id", nullable = false, updatable = false)
    private UUID warehouseId;

    @Column(name = "from_warehouse_id", updatable = false)
    private UUID fromWarehouseId;

    @Column(name = "status", nullable = false, length = 16, updatable = false)
    private String status;

    @Column(name = "note", length = 500, updatable = false)
    private String note;

    @Column(name = "reason", length = 500, updatable = false)
    private String reason;

    @Column(name = "changed_by_user_id", updatable = false)
    private UUID changedByUserId;

    protected VehicleChangeJpaEntity() {
    }

    public VehicleChangeJpaEntity(UUID id, VehicleJpaEntity vehicle, String kind, UUID fromWarehouseId, String reason,
                                  UUID changedByUserId) {
        super(id);
        this.vehicleId = vehicle.getId();
        this.kind = kind;
        this.plate = vehicle.getPlate();
        this.vehicleTypeId = vehicle.getVehicleTypeId();
        this.warehouseId = vehicle.getWarehouseId();
        this.fromWarehouseId = fromWarehouseId;
        this.status = vehicle.getStatus();
        this.note = vehicle.getNote();
        this.reason = reason;
        this.changedByUserId = changedByUserId;
    }

    public UUID getVehicleId() { return vehicleId; }
    public String getKind() { return kind; }
    public String getPlate() { return plate; }
    public UUID getVehicleTypeId() { return vehicleTypeId; }
    public UUID getWarehouseId() { return warehouseId; }
    public UUID getFromWarehouseId() { return fromWarehouseId; }
    public String getStatus() { return status; }
    public String getNote() { return note; }
    public String getReason() { return reason; }
    public UUID getChangedByUserId() { return changedByUserId; }
}
