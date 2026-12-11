package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.UUID;

/**
 * One of the company's own vehicles, kept by one warehouse (table {@code fulfillment.vehicle}; kltn-docs 09 BR-48,
 * open-questions XR-1). {@code plate} is the plate as typed, upper-cased; {@code plateKey} is the same plate with
 * only its letters and digits, the one that must be unique ({@code uk_vehicle_plate_key}), so "29C-123.45" and
 * "29C12345" are one vehicle. The AVAILABLE vehicles of a type at a warehouse are how many of that type a load plan
 * there may use (BR-12).
 */
@Entity
@Table(name = "vehicle", schema = "fulfillment")
public class VehicleJpaEntity extends BaseEntity {

    @Column(name = "plate", nullable = false, length = 20)
    private String plate;

    @Column(name = "plate_key", nullable = false, length = 20)
    private String plateKey;

    @Column(name = "vehicle_type_id", nullable = false)
    private UUID vehicleTypeId;

    @Column(name = "warehouse_id", nullable = false)
    private UUID warehouseId;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "note", length = 500)
    private String note;

    protected VehicleJpaEntity() {
    }

    public VehicleJpaEntity(UUID id, UUID warehouseId) {
        super(id);
        this.warehouseId = warehouseId;
    }

    /** Everything a manager may change in place: the warehouse changes only by {@link #moveTo}. */
    public void apply(String plate, String plateKey, UUID vehicleTypeId, String status, String note) {
        this.plate = plate;
        this.plateKey = plateKey;
        this.vehicleTypeId = vehicleTypeId;
        this.status = status;
        this.note = note;
    }

    public void changeStatus(String status) {
        this.status = status;
    }

    public void moveTo(UUID warehouseId) {
        this.warehouseId = warehouseId;
    }

    public String getPlate() { return plate; }
    public String getPlateKey() { return plateKey; }
    public UUID getVehicleTypeId() { return vehicleTypeId; }
    public UUID getWarehouseId() { return warehouseId; }
    public String getStatus() { return status; }
    public String getNote() { return note; }
}
