package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.AuditableEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * {@code ordering.freight_budget_setting} (V20270203000100; VC-4, VC-12, VC-14): the one row of the vehicle budget
 * parameters. Not a {@code BaseEntity}: its key is the constant 1 ({@code ck_freight_budget_setting_single}), not a
 * UUID, and the row is seeded by the migration - the application only ever loads and updates it, so Spring Data's
 * new-or-not question never arises.
 *
 * <p>The version is the optimistic lock the update names (HOP-DONG-API S2); the audit columns come from
 * {@link AuditableEntity}, so {@code last_modified_at} is when it last changed.</p>
 */
@Entity
@Table(name = "freight_budget_setting", schema = "ordering")
public class FreightBudgetSettingJpaEntity extends AuditableEntity {

    /** The only id the table allows. */
    public static final short SINGLE_ID = 1;

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private Short id;

    @Column(name = "contingency_percent", nullable = false, precision = 5, scale = 2)
    private BigDecimal contingencyPercent;

    @Column(name = "overrun_threshold_percent", nullable = false, precision = 5, scale = 2)
    private BigDecimal overrunThresholdPercent;

    @Column(name = "updated_by")
    private UUID updatedBy;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    protected FreightBudgetSettingJpaEntity() {
    }

    /** The new values and who set them; the version moves at flush. */
    public void apply(BigDecimal contingency, BigDecimal threshold, UUID by) {
        this.contingencyPercent = contingency;
        this.overrunThresholdPercent = threshold;
        this.updatedBy = by;
    }

    public Short getId() { return id; }
    public BigDecimal getContingencyPercent() { return contingencyPercent; }
    public BigDecimal getOverrunThresholdPercent() { return overrunThresholdPercent; }
    public UUID getUpdatedBy() { return updatedBy; }
    public long getVersion() { return version; }
}
