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
import java.time.LocalDate;
import java.util.UUID;

/** {@code ordering.plate_set_change} (V20270420000800): one line of a plate set's history, written once. */
@Entity
@Table(name = "plate_set_change", schema = "ordering")
public class PlateSetChangeJpaEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "plate_set_id", nullable = false, updatable = false) private UUID plateSetId;
    @Column(name = "action", nullable = false, updatable = false, length = 24) private String action;
    @Column(name = "cost_before", updatable = false, precision = 19, scale = 0) private BigDecimal costBefore;
    @Column(name = "cost_after", updatable = false, precision = 19, scale = 0) private BigDecimal costAfter;
    @Column(name = "holder_before", updatable = false) private UUID holderBefore;
    @Column(name = "holder_after", updatable = false) private UUID holderAfter;
    @Column(name = "extended_until_before", updatable = false) private LocalDate extendedUntilBefore;
    @Column(name = "extended_until_after", updatable = false) private LocalDate extendedUntilAfter;
    @Column(name = "extended_units_before", updatable = false) private Long extendedUnitsBefore;
    @Column(name = "extended_units_after", updatable = false) private Long extendedUnitsAfter;
    @Column(name = "note", updatable = false, length = 500) private String note;
    @Column(name = "production_order_id", updatable = false) private UUID productionOrderId;
    @Column(name = "changed_by", updatable = false) private UUID changedBy;
    @Column(name = "changed_at", nullable = false, updatable = false) private Instant changedAt;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    @Transient
    private boolean fresh;

    protected PlateSetChangeJpaEntity() {
    }

    @SuppressWarnings("java:S107") // one argument per column
    public PlateSetChangeJpaEntity(UUID id, UUID plateSetId, String action, BigDecimal costBefore,
                                   BigDecimal costAfter, UUID holderBefore, UUID holderAfter,
                                   LocalDate extendedUntilBefore, LocalDate extendedUntilAfter,
                                   Long extendedUnitsBefore, Long extendedUnitsAfter, String note,
                                   UUID productionOrderId, UUID changedBy, Instant changedAt) {
        this.id = id;
        this.plateSetId = plateSetId;
        this.action = action;
        this.costBefore = costBefore;
        this.costAfter = costAfter;
        this.holderBefore = holderBefore;
        this.holderAfter = holderAfter;
        this.extendedUntilBefore = extendedUntilBefore;
        this.extendedUntilAfter = extendedUntilAfter;
        this.extendedUnitsBefore = extendedUnitsBefore;
        this.extendedUnitsAfter = extendedUnitsAfter;
        this.note = note;
        this.productionOrderId = productionOrderId;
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

    public UUID getPlateSetId() { return plateSetId; }
    public String getAction() { return action; }
    public BigDecimal getCostBefore() { return costBefore; }
    public BigDecimal getCostAfter() { return costAfter; }
    public UUID getHolderBefore() { return holderBefore; }
    public UUID getHolderAfter() { return holderAfter; }
    public LocalDate getExtendedUntilBefore() { return extendedUntilBefore; }
    public LocalDate getExtendedUntilAfter() { return extendedUntilAfter; }
    public Long getExtendedUnitsBefore() { return extendedUnitsBefore; }
    public Long getExtendedUnitsAfter() { return extendedUnitsAfter; }
    public String getNote() { return note; }
    public UUID getProductionOrderId() { return productionOrderId; }
    public UUID getChangedBy() { return changedBy; }
    public Instant getChangedAt() { return changedAt; }
}
