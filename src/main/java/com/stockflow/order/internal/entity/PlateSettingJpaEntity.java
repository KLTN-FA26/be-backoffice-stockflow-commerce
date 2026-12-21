package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.AuditableEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/** {@code ordering.plate_setting} (V20270420000800): the one row of the plate sets' setting. */
@Entity
@Table(name = "plate_setting", schema = "ordering")
public class PlateSettingJpaEntity extends AuditableEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private Short id;

    @Column(name = "expiry_notice_days", nullable = false)
    private short expiryNoticeDays;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    protected PlateSettingJpaEntity() {
    }

    public void apply(int expiryNoticeDays) {
        this.expiryNoticeDays = (short) expiryNoticeDays;
    }

    public Short getId() { return id; }
    public int getExpiryNoticeDays() { return expiryNoticeDays; }
    public long getVersion() { return version; }
}
