package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.UUID;

/**
 * The profile of one of the company's drivers, kept by one warehouse (table {@code fulfillment.driver_profile};
 * kltn-docs 09 §3 DriverProfile, BR-48). The driver is a staff account of the role DRIVER ({@code userId}, one profile
 * each: {@code uk_driver_profile_user}); the name shown is the account's, read through {@code identity :: api}. The
 * account and the warehouse are fixed here: the warehouse changes only by {@link #moveTo}, a transfer.
 */
@Entity
@Table(name = "driver_profile", schema = "fulfillment")
public class DriverProfileJpaEntity extends BaseEntity {

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "warehouse_id", nullable = false)
    private UUID warehouseId;

    @Column(name = "license_class", nullable = false, length = 4)
    private String licenseClass;

    @Column(name = "phone", nullable = false, length = 32)
    private String phone;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "note", length = 500)
    private String note;

    protected DriverProfileJpaEntity() {
    }

    public DriverProfileJpaEntity(UUID id, UUID userId, UUID warehouseId, String status) {
        super(id);
        this.userId = userId;
        this.warehouseId = warehouseId;
        this.status = status;
    }

    /** Everything a manager may change in place: neither the account nor the warehouse. */
    public void apply(String licenseClass, String phone, String note) {
        this.licenseClass = licenseClass;
        this.phone = phone;
        this.note = note;
    }

    public void changeStatus(String status) {
        this.status = status;
    }

    public void moveTo(UUID warehouseId) {
        this.warehouseId = warehouseId;
    }

    public UUID getUserId() { return userId; }
    public UUID getWarehouseId() { return warehouseId; }
    public String getLicenseClass() { return licenseClass; }
    public String getPhone() { return phone; }
    public String getStatus() { return status; }
    public String getNote() { return note; }
}
