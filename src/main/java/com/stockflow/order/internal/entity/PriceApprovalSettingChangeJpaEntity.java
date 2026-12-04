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
 * {@code ordering.price_approval_setting_change} (V20270303000100; Q6): one change of the price-approval threshold - who,
 * when, from, to, why. Append-only in the table ({@code tg_price_approval_setting_change_append_only}), so every column
 * is insert-only here.
 *
 * <p>{@link Persistable} with an explicit new flag: with an assigned key and no version Spring Data would otherwise
 * merge - a SELECT before every INSERT.</p>
 */
@Entity
@Table(name = "price_approval_setting_change", schema = "ordering")
public class PriceApprovalSettingChangeJpaEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "changed_at", nullable = false, updatable = false) private Instant changedAt;
    @Column(name = "changed_by", nullable = false, updatable = false) private UUID changedBy;
    @Column(name = "threshold_before", nullable = false, updatable = false, precision = 5, scale = 2)
    private BigDecimal thresholdBefore;
    @Column(name = "threshold_after", nullable = false, updatable = false, precision = 5, scale = 2)
    private BigDecimal thresholdAfter;
    @Column(name = "note", updatable = false, length = 500) private String note;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    @Transient
    private boolean fresh;

    protected PriceApprovalSettingChangeJpaEntity() {
    }

    public PriceApprovalSettingChangeJpaEntity(UUID id, Instant changedAt, UUID changedBy, BigDecimal thresholdBefore,
                                               BigDecimal thresholdAfter, String note) {
        this.id = id;
        this.changedAt = changedAt;
        this.changedBy = changedBy;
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
    public BigDecimal getThresholdBefore() { return thresholdBefore; }
    public BigDecimal getThresholdAfter() { return thresholdAfter; }
    public String getNote() { return note; }
}
