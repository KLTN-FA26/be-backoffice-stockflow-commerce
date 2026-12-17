package com.stockflow.order.internal.entity;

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
 * {@code ordering.sku_cost_sheet_change} (V20270420000200; ADR-0021): one event in the life of a SKU's cost sheets -
 * entered, extended, copied from the parent SKU, superseded. Append-only
 * ({@code tg_sku_cost_sheet_change_append_only}); {@code cost_sheet_id} has no key, like every log here.
 */
@Entity
@Table(name = "sku_cost_sheet_change", schema = "ordering")
public class SkuCostSheetChangeJpaEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "cost_sheet_id", nullable = false, updatable = false) private UUID costSheetId;
    @Column(name = "sku", nullable = false, updatable = false, length = 64) private String sku;
    @Column(name = "action", nullable = false, updatable = false, length = 24) private String action;
    @Column(name = "changed_by", updatable = false) private UUID changedBy;
    @Column(name = "changed_at", nullable = false, updatable = false) private Instant changedAt;
    @Column(name = "note", updatable = false, length = 500) private String note;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    @Transient
    private boolean fresh;

    protected SkuCostSheetChangeJpaEntity() {
    }

    public SkuCostSheetChangeJpaEntity(UUID id, UUID costSheetId, String sku, String action, UUID changedBy,
                                       Instant changedAt, String note) {
        this.id = id;
        this.costSheetId = costSheetId;
        this.sku = sku;
        this.action = action;
        this.changedBy = changedBy;
        this.changedAt = changedAt;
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

    public UUID getCostSheetId() { return costSheetId; }
    public String getSku() { return sku; }
    public String getAction() { return action; }
    public UUID getChangedBy() { return changedBy; }
    public Instant getChangedAt() { return changedAt; }
    public String getNote() { return note; }
}
