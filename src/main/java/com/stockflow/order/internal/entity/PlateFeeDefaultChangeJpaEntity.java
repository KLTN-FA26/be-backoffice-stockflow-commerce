package com.stockflow.order.internal.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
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
 * {@code ordering.plate_fee_default_change} (V20270303000200): one create, change or removal of a default plate fee.
 * Append-only ({@code tg_plate_fee_default_change_append_only}); it names the product and colours itself and has no key
 * to the row, so a removed default keeps its history.
 *
 * <p>{@link Persistable} with an explicit new flag, as every append-only log here.</p>
 */
@Entity
@Table(name = "plate_fee_default_change", schema = "ordering")
public class PlateFeeDefaultChangeJpaEntity implements Persistable<UUID> {

    /** What happened to the row. */
    public enum Action { CREATE, UPDATE, DELETE }

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "plate_fee_default_id", nullable = false, updatable = false) private UUID plateFeeDefaultId;
    @Enumerated(EnumType.STRING)
    @Column(name = "action", nullable = false, updatable = false, length = 8) private Action action;
    @Column(name = "product_id", updatable = false) private UUID productId;
    @Column(name = "colour_count", updatable = false) private Short colourCount;
    @Column(name = "amount_before", updatable = false, precision = 19, scale = 4) private BigDecimal amountBefore;
    @Column(name = "amount_after", updatable = false, precision = 19, scale = 4) private BigDecimal amountAfter;
    @Column(name = "tax_rate_before", updatable = false, precision = 5, scale = 2) private BigDecimal taxRateBefore;
    @Column(name = "tax_rate_after", updatable = false, precision = 5, scale = 2) private BigDecimal taxRateAfter;
    @Column(name = "changed_at", nullable = false, updatable = false) private Instant changedAt;
    @Column(name = "changed_by", nullable = false, updatable = false) private UUID changedBy;
    @Column(name = "note", updatable = false, length = 500) private String note;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    @Transient
    private boolean fresh;

    protected PlateFeeDefaultChangeJpaEntity() {
    }

    /** One log row: {@code before} is null on a create, {@code after} null on a removal. */
    public PlateFeeDefaultChangeJpaEntity(UUID id, Action action, PlateFeeDefaultJpaEntity row, BigDecimal amountBefore,
                                          BigDecimal taxRateBefore, BigDecimal amountAfter, BigDecimal taxRateAfter,
                                          Instant changedAt, UUID changedBy, String note) {
        this.id = id;
        this.plateFeeDefaultId = row.getId();
        this.action = action;
        this.productId = row.getProductId();
        this.colourCount = row.getColourCount() == null ? null : row.getColourCount().shortValue();
        this.amountBefore = amountBefore;
        this.amountAfter = amountAfter;
        this.taxRateBefore = taxRateBefore;
        this.taxRateAfter = taxRateAfter;
        this.changedAt = changedAt;
        this.changedBy = changedBy;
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

    public UUID getPlateFeeDefaultId() { return plateFeeDefaultId; }
    public Action getAction() { return action; }
    public UUID getProductId() { return productId; }
    public Integer getColourCount() { return colourCount == null ? null : colourCount.intValue(); }
    public BigDecimal getAmountBefore() { return amountBefore; }
    public BigDecimal getAmountAfter() { return amountAfter; }
    public BigDecimal getTaxRateBefore() { return taxRateBefore; }
    public BigDecimal getTaxRateAfter() { return taxRateAfter; }
    public Instant getChangedAt() { return changedAt; }
    public UUID getChangedBy() { return changedBy; }
    public String getNote() { return note; }
}
