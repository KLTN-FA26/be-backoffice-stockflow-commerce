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
 * {@code ordering.plate_price_change}: one create, change or removal of a plate price - who, when, before, after, why.
 * Append-only ({@code tg_plate_price_change_append_only}). It names the method and the type itself, with no key to the
 * price row, so a removed price keeps its history.
 *
 * <p>{@link Persistable} with an explicit new flag, as every append-only log here.</p>
 */
@Entity
@Table(name = "plate_price_change", schema = "ordering")
public class PlatePriceChangeJpaEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "plate_price_id", nullable = false, updatable = false) private UUID platePriceId;
    @Column(name = "action", nullable = false, updatable = false, length = 8) private String action;
    @Column(name = "method_code", nullable = false, updatable = false, length = 32) private String methodCode;
    @Column(name = "print_product_type_id", updatable = false) private UUID printProductTypeId;
    @Column(name = "unit_price_before", updatable = false, precision = 19, scale = 0) private BigDecimal unitPriceBefore;
    @Column(name = "unit_price_after", updatable = false, precision = 19, scale = 0) private BigDecimal unitPriceAfter;
    @Column(name = "note", updatable = false, length = 500) private String note;
    @Column(name = "changed_by", nullable = false, updatable = false) private UUID changedBy;
    @Column(name = "changed_at", nullable = false, updatable = false) private Instant changedAt;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    @Transient
    private boolean fresh;

    protected PlatePriceChangeJpaEntity() {
    }

    /**
     * What happened to {@code price}: created ({@code before} null), changed, or removed ({@code after} null) - exactly
     * the shapes {@code ck_plate_price_change_shape} allows.
     */
    public PlatePriceChangeJpaEntity(UUID id, PlatePriceJpaEntity price, BigDecimal before, BigDecimal after,
                                     String note, UUID changedBy, Instant changedAt) {
        this.id = id;
        this.platePriceId = price.getId();
        this.action = before == null ? "CREATE" : after == null ? "DELETE" : "UPDATE";
        this.methodCode = price.getMethodCode();
        this.printProductTypeId = price.getPrintProductTypeId();
        this.unitPriceBefore = before;
        this.unitPriceAfter = after;
        this.note = note;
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

    public String getAction() { return action; }
    public String getMethodCode() { return methodCode; }
    public UUID getPrintProductTypeId() { return printProductTypeId; }
    public BigDecimal getUnitPriceBefore() { return unitPriceBefore; }
    public BigDecimal getUnitPriceAfter() { return unitPriceAfter; }
    public String getNote() { return note; }
    public UUID getChangedBy() { return changedBy; }
    public Instant getChangedAt() { return changedAt; }
}
