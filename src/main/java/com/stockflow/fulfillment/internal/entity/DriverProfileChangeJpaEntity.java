package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.UUID;

/**
 * One change of a driver profile, kept for good (table {@code fulfillment.driver_profile_change}; kltn-docs 09 BR-48
 * "lưu nhật ký sửa"): the profile as it stood after the change, on a transfer ({@code TRANSFERRED}) the warehouse it
 * left, and the reason of a transfer or a status change ({@code ck_driver_profile_change_*}). Written once, never
 * changed ({@code tg_driver_profile_change_append_only}). Who changed it is {@code created_by} (the username, as every
 * row has it) and {@code changedByUserId}.
 */
@Entity
@Table(name = "driver_profile_change", schema = "fulfillment")
public class DriverProfileChangeJpaEntity extends BaseEntity {

    @Column(name = "driver_profile_id", nullable = false, updatable = false)
    private UUID driverProfileId;

    @Column(name = "kind", nullable = false, length = 16, updatable = false)
    private String kind;

    @Column(name = "warehouse_id", nullable = false, updatable = false)
    private UUID warehouseId;

    @Column(name = "from_warehouse_id", updatable = false)
    private UUID fromWarehouseId;

    @Column(name = "license_class", nullable = false, length = 4, updatable = false)
    private String licenseClass;

    @Column(name = "phone", nullable = false, length = 32, updatable = false)
    private String phone;

    @Column(name = "status", nullable = false, length = 16, updatable = false)
    private String status;

    @Column(name = "note", length = 500, updatable = false)
    private String note;

    @Column(name = "reason", length = 500, updatable = false)
    private String reason;

    @Column(name = "changed_by_user_id", updatable = false)
    private UUID changedByUserId;

    protected DriverProfileChangeJpaEntity() {
    }

    public DriverProfileChangeJpaEntity(UUID id, DriverProfileJpaEntity profile, String kind, UUID fromWarehouseId,
                                        String reason, UUID changedByUserId) {
        super(id);
        this.driverProfileId = profile.getId();
        this.kind = kind;
        this.warehouseId = profile.getWarehouseId();
        this.fromWarehouseId = fromWarehouseId;
        this.licenseClass = profile.getLicenseClass();
        this.phone = profile.getPhone();
        this.status = profile.getStatus();
        this.note = profile.getNote();
        this.reason = reason;
        this.changedByUserId = changedByUserId;
    }

    public UUID getDriverProfileId() { return driverProfileId; }
    public String getKind() { return kind; }
    public UUID getWarehouseId() { return warehouseId; }
    public UUID getFromWarehouseId() { return fromWarehouseId; }
    public String getLicenseClass() { return licenseClass; }
    public String getPhone() { return phone; }
    public String getStatus() { return status; }
    public String getNote() { return note; }
    public String getReason() { return reason; }
    public UUID getChangedByUserId() { return changedByUserId; }
}
