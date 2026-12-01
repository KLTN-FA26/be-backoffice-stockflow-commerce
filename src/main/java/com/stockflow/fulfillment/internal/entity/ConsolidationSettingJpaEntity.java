package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.AuditableEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.util.UUID;

/**
 * {@code fulfillment.consolidation_setting} (V20270204000110; VC-13): the one row of the consolidation switch. Not a
 * {@code BaseEntity}: its key is the constant 1 ({@code ck_consolidation_setting_single}), and the row is seeded by the
 * migration - the application only loads and updates it. The version is the optimistic lock the switch names
 * (HOP-DONG-API S5); {@code last_modified_at} is when it last moved.
 */
@Entity
@Table(name = "consolidation_setting", schema = "fulfillment")
public class ConsolidationSettingJpaEntity extends AuditableEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private Short id;

    @Column(name = "consolidation_allowed", nullable = false)
    private boolean consolidationAllowed;

    @Column(name = "updated_by")
    private UUID updatedBy;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    protected ConsolidationSettingJpaEntity() {
    }

    /** The new value and who switched it; the version moves at flush. */
    public void apply(boolean allowed, UUID by) {
        this.consolidationAllowed = allowed;
        this.updatedBy = by;
    }

    public Short getId() { return id; }
    public boolean isConsolidationAllowed() { return consolidationAllowed; }
    public UUID getUpdatedBy() { return updatedBy; }
    public long getVersion() { return version; }
}
