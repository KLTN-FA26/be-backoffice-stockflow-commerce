package com.stockflow.order.internal.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.springframework.data.domain.Persistable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * {@code ordering.freight_budget_setting_change} (V20270204000100; VC-14): one change of the vehicle budget parameters.
 * Append-only in the table ({@code tg_freight_budget_setting_change_append_only}), so every column is insert-only here
 * and Hibernate never writes an UPDATE the trigger would refuse.
 *
 * <p>{@link Persistable} with an explicit new flag: with an assigned key and no version Spring Data would otherwise
 * merge - a SELECT before every INSERT.</p>
 */
@Entity
@Table(name = "freight_budget_setting_change", schema = "ordering")
public class FreightBudgetSettingChangeJpaEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "changed_at", nullable = false, updatable = false) private Instant changedAt;
    @Column(name = "changed_by", nullable = false, updatable = false) private UUID changedBy;
    @Column(name = "contingency_before", nullable = false, updatable = false, precision = 5, scale = 2)
    private BigDecimal contingencyBefore;
    @Column(name = "contingency_after", nullable = false, updatable = false, precision = 5, scale = 2)
    private BigDecimal contingencyAfter;
    @Column(name = "threshold_before", nullable = false, updatable = false, precision = 5, scale = 2)
    private BigDecimal thresholdBefore;
    @Column(name = "threshold_after", nullable = false, updatable = false, precision = 5, scale = 2)
    private BigDecimal thresholdAfter;
    @Column(name = "note", updatable = false, length = 500) private String note;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    @Transient
    private boolean fresh;

    protected FreightBudgetSettingChangeJpaEntity() {
    }

    public FreightBudgetSettingChangeJpaEntity(UUID id, Instant changedAt, UUID changedBy, BigDecimal contingencyBefore,
                                               BigDecimal contingencyAfter, BigDecimal thresholdBefore,
                                               BigDecimal thresholdAfter, String note) {
        this.id = id;
        this.changedAt = changedAt;
        this.changedBy = changedBy;
        this.contingencyBefore = contingencyBefore;
        this.contingencyAfter = contingencyAfter;
        this.thresholdBefore = thresholdBefore;
        this.thresholdAfter = thresholdAfter;
        this.note = note;
        this.createdAt = changedAt;
        this.fresh = true;
    }

    @PostLoad
    @PostPersist
    void stored() {
        fresh = false;
    }

    @Override
    public UUID getId() { return id; }

    @Override
    public boolean isNew() { return fresh; }

    public Instant getChangedAt() { return changedAt; }
    public UUID getChangedBy() { return changedBy; }
    public BigDecimal getContingencyBefore() { return contingencyBefore; }
    public BigDecimal getContingencyAfter() { return contingencyAfter; }
    public BigDecimal getThresholdBefore() { return thresholdBefore; }
    public BigDecimal getThresholdAfter() { return thresholdAfter; }
    public String getNote() { return note; }
}
