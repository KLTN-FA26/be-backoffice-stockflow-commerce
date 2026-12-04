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
 * {@code ordering.price_approval_setting} (V20270303000100; 14 BR-10, pricing plan 2026-12-03 Q6): the one row of the
 * price-approval threshold. Not a {@code BaseEntity}: its key is the constant 1 ({@code ck_price_approval_setting_single})
 * and the migration seeds the row, so the application only loads and updates it and Spring Data's new-or-not question
 * never arises (as {@link FreightBudgetSettingJpaEntity}).
 *
 * <p>The version is the optimistic lock the update names; {@code last_modified_at} is when it last changed.</p>
 */
@Entity
@Table(name = "price_approval_setting", schema = "ordering")
public class PriceApprovalSettingJpaEntity extends AuditableEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private Short id;

    @Column(name = "threshold_percent", nullable = false, precision = 5, scale = 2)
    private BigDecimal thresholdPercent;

    @Column(name = "updated_by")
    private UUID updatedBy;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    protected PriceApprovalSettingJpaEntity() {
    }

    /** The new threshold and who set it; the version moves at flush. */
    public void apply(BigDecimal threshold, UUID by) {
        this.thresholdPercent = threshold;
        this.updatedBy = by;
    }

    public Short getId() { return id; }
    public BigDecimal getThresholdPercent() { return thresholdPercent; }
    public UUID getUpdatedBy() { return updatedBy; }
    public long getVersion() { return version; }
}
