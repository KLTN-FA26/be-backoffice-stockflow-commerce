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
 * {@code ordering.margin_policy_change} (V20270420000100; ADR-0021, BR-Q07): one change of one layer of the margin
 * policy or of a setting - who, when, before, after, why. Append-only ({@code tg_margin_policy_change_append_only});
 * what the layer and the field allow is {@code ck_margin_policy_change_target} / {@code _values}. Its ids name rows
 * that may be gone, so they carry no key.
 *
 * <p>{@link Persistable} with an explicit new flag, as every append-only log here.</p>
 */
@Entity
@Table(name = "margin_policy_change", schema = "ordering")
public class MarginPolicyChangeJpaEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "layer", nullable = false, updatable = false, length = 16) private String layer;
    @Column(name = "print_product_type_id", updatable = false) private UUID printProductTypeId;
    @Column(name = "cost_sheet_id", updatable = false) private UUID costSheetId;
    @Column(name = "min_cartons", updatable = false) private Integer minCartons;
    @Column(name = "field", nullable = false, updatable = false, length = 32) private String field;
    @Column(name = "min_before", updatable = false, precision = 6, scale = 2) private BigDecimal minBefore;
    @Column(name = "target_before", updatable = false, precision = 6, scale = 2) private BigDecimal targetBefore;
    @Column(name = "min_after", updatable = false, precision = 6, scale = 2) private BigDecimal minAfter;
    @Column(name = "target_after", updatable = false, precision = 6, scale = 2) private BigDecimal targetAfter;
    @Column(name = "value_before", updatable = false) private Integer valueBefore;
    @Column(name = "value_after", updatable = false) private Integer valueAfter;
    @Column(name = "note", updatable = false, length = 500) private String note;
    @Column(name = "quote_price_review_id", updatable = false) private UUID quotePriceReviewId;
    @Column(name = "changed_by", nullable = false, updatable = false) private UUID changedBy;
    @Column(name = "changed_at", nullable = false, updatable = false) private Instant changedAt;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    @Transient
    private boolean fresh;

    protected MarginPolicyChangeJpaEntity() {
    }

    /** What a log row says; the target and value columns not given stay null. */
    public record Values(String layer, UUID printProductTypeId, UUID costSheetId, Integer minCartons, String field,
                         BigDecimal minBefore, BigDecimal targetBefore, BigDecimal minAfter, BigDecimal targetAfter,
                         Integer valueBefore, Integer valueAfter, String note, UUID quotePriceReviewId) {
    }

    public MarginPolicyChangeJpaEntity(UUID id, Values values, UUID changedBy, Instant changedAt) {
        this.id = id;
        this.layer = values.layer();
        this.printProductTypeId = values.printProductTypeId();
        this.costSheetId = values.costSheetId();
        this.minCartons = values.minCartons();
        this.field = values.field();
        this.minBefore = values.minBefore();
        this.targetBefore = values.targetBefore();
        this.minAfter = values.minAfter();
        this.targetAfter = values.targetAfter();
        this.valueBefore = values.valueBefore();
        this.valueAfter = values.valueAfter();
        this.note = values.note();
        this.quotePriceReviewId = values.quotePriceReviewId();
        this.changedBy = changedBy;
        this.changedAt = changedAt;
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

    public String getLayer() { return layer; }
    public UUID getPrintProductTypeId() { return printProductTypeId; }
    public UUID getCostSheetId() { return costSheetId; }
    public Integer getMinCartons() { return minCartons; }
    public String getField() { return field; }
    public BigDecimal getMinBefore() { return minBefore; }
    public BigDecimal getTargetBefore() { return targetBefore; }
    public BigDecimal getMinAfter() { return minAfter; }
    public BigDecimal getTargetAfter() { return targetAfter; }
    public Integer getValueBefore() { return valueBefore; }
    public Integer getValueAfter() { return valueAfter; }
    public String getNote() { return note; }
    public UUID getQuotePriceReviewId() { return quotePriceReviewId; }
    public UUID getChangedBy() { return changedBy; }
    public Instant getChangedAt() { return changedAt; }
}
