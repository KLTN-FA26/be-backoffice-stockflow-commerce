package com.stockflow.fulfillment.internal.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.util.UUID;

/**
 * {@code fulfillment.consolidation_setting_change} (V20270204000110; VC-13): one switch of the consolidation setting.
 * Append-only in the table ({@code tg_consolidation_setting_change_append_only}), so every column is insert-only here.
 * {@link Persistable} with an explicit new flag: with an assigned key and no version Spring Data would otherwise merge.
 */
@Entity
@Table(name = "consolidation_setting_change", schema = "fulfillment")
public class ConsolidationSettingChangeJpaEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "changed_at", nullable = false, updatable = false) private Instant changedAt;
    @Column(name = "changed_by", nullable = false, updatable = false) private UUID changedBy;
    @Column(name = "allowed_before", nullable = false, updatable = false) private boolean allowedBefore;
    @Column(name = "allowed_after", nullable = false, updatable = false) private boolean allowedAfter;
    @Column(name = "note", updatable = false, length = 500) private String note;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    @Transient
    private boolean fresh;

    protected ConsolidationSettingChangeJpaEntity() {
    }

    public ConsolidationSettingChangeJpaEntity(UUID id, Instant changedAt, UUID changedBy, boolean allowedBefore,
                                               boolean allowedAfter, String note) {
        this.id = id;
        this.changedAt = changedAt;
        this.changedBy = changedBy;
        this.allowedBefore = allowedBefore;
        this.allowedAfter = allowedAfter;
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
    public boolean isAllowedBefore() { return allowedBefore; }
    public boolean isAllowedAfter() { return allowedAfter; }
    public String getNote() { return note; }
}
