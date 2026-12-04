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
 * {@code ordering.freight_distance_policy} (V20270303000300; pricing plan 2026-12-03 section 2): one saved version of the
 * shipping fee policy. Append-only ({@code tg_freight_distance_policy_append_only}): a change is a new version, so the
 * versions are the change log and a quote that keeps a version's id keeps its figures. Its bands are
 * {@link FreightDistanceBandJpaEntity} rows, read by the policy id.
 *
 * <p>{@link Persistable} with an explicit new flag: an assigned key and no version column.</p>
 */
@Entity
@Table(name = "freight_distance_policy", schema = "ordering")
public class FreightDistancePolicyJpaEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "version_no", nullable = false, updatable = false) private int versionNo;
    @Column(name = "minimum_fee", nullable = false, updatable = false, precision = 19, scale = 4)
    private BigDecimal minimumFee;
    @Column(name = "rounding_step", nullable = false, updatable = false, precision = 19, scale = 4)
    private BigDecimal roundingStep;
    @Column(name = "note", updatable = false, length = 500) private String note;
    @Column(name = "saved_at", nullable = false, updatable = false) private Instant savedAt;
    @Column(name = "saved_by", updatable = false) private UUID savedBy;

    @Transient
    private boolean fresh;

    protected FreightDistancePolicyJpaEntity() {
    }

    public FreightDistancePolicyJpaEntity(UUID id, int versionNo, BigDecimal minimumFee, BigDecimal roundingStep,
                                          String note, Instant savedAt, UUID savedBy) {
        this.id = id;
        this.versionNo = versionNo;
        this.minimumFee = minimumFee;
        this.roundingStep = roundingStep;
        this.note = note;
        this.savedAt = savedAt;
        this.savedBy = savedBy;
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

    public int getVersionNo() { return versionNo; }
    public BigDecimal getMinimumFee() { return minimumFee; }
    public BigDecimal getRoundingStep() { return roundingStep; }
    public String getNote() { return note; }
    public Instant getSavedAt() { return savedAt; }
    public UUID getSavedBy() { return savedBy; }
}
