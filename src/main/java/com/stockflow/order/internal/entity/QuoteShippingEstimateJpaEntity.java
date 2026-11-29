package com.stockflow.order.internal.entity;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * {@code ordering.quote_shipping_estimate} (HOP-DONG-API-2 SE3): a Sales shipping estimate of a quote, asked on demand
 * ({@link #ON_DEMAND}) or kept when a revision was sent ({@link #SENT}). Staff only: the customer's quote never reads
 * this table. Append-only in the table ({@code tg_quote_shipping_estimate_append_only}), so every column is insert-only
 * here and Hibernate never writes an UPDATE the trigger would refuse.
 *
 * <p>The JSON columns hold the service's own shapes: {@code missing} the lines left out with their reason,
 * {@code wholeVehicles} the vehicle options of the whole quote, {@code perBatchVehicles} those of one even batch with
 * that batch's totals.</p>
 *
 * <p>{@link Persistable} with an explicit new flag: with an assigned key and no version Spring Data would otherwise
 * merge - a SELECT before every INSERT.</p>
 */
@Entity
@Table(name = "quote_shipping_estimate", schema = "ordering")
public class QuoteShippingEstimateJpaEntity implements Persistable<UUID> {

    public static final String ON_DEMAND = "ON_DEMAND";
    public static final String SENT = "SENT";

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "quote_id", nullable = false, updatable = false) private UUID quoteId;
    @Column(name = "revision", nullable = false, updatable = false) private int revision;
    @Column(name = "kind", nullable = false, updatable = false, length = 16) private String kind;
    @Column(name = "lines_fingerprint", nullable = false, updatable = false, length = 64,
            columnDefinition = "bpchar(64)")
    private String linesFingerprint;
    @Column(name = "planned_delivery_batches", nullable = false, updatable = false) private short plannedDeliveryBatches;
    @Column(name = "cartons", nullable = false, updatable = false) private int cartons;
    @Column(name = "volume_m3", nullable = false, updatable = false, precision = 12, scale = 3)
    private BigDecimal volumeM3;
    @Column(name = "weight_kg", nullable = false, updatable = false, precision = 12, scale = 1)
    private BigDecimal weightKg;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "missing", nullable = false, updatable = false, columnDefinition = "jsonb")
    private JsonNode missing;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "whole_vehicles", updatable = false, columnDefinition = "jsonb")
    private JsonNode wholeVehicles;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "per_batch_vehicles", updatable = false, columnDefinition = "jsonb")
    private JsonNode perBatchVehicles;
    @Column(name = "computed_by", nullable = false, updatable = false) private UUID computedBy;
    @Column(name = "computed_at", nullable = false, updatable = false) private Instant computedAt;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    @Transient
    private boolean fresh;

    protected QuoteShippingEstimateJpaEntity() {
    }

    public QuoteShippingEstimateJpaEntity(UUID id, UUID quoteId, int revision, String kind, String linesFingerprint,
                                          int plannedDeliveryBatches, int cartons, BigDecimal volumeM3,
                                          BigDecimal weightKg, JsonNode missing, JsonNode wholeVehicles,
                                          JsonNode perBatchVehicles, UUID computedBy, Instant computedAt) {
        this.id = id;
        this.quoteId = quoteId;
        this.revision = revision;
        this.kind = kind;
        this.linesFingerprint = linesFingerprint;
        this.plannedDeliveryBatches = (short) plannedDeliveryBatches;
        this.cartons = cartons;
        this.volumeM3 = volumeM3;
        this.weightKg = weightKg;
        this.missing = missing;
        this.wholeVehicles = wholeVehicles;
        this.perBatchVehicles = perBatchVehicles;
        this.computedBy = computedBy;
        this.computedAt = computedAt;
        this.createdAt = computedAt;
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

    public UUID getQuoteId() { return quoteId; }
    public int getRevision() { return revision; }
    public String getKind() { return kind; }
    public String getLinesFingerprint() { return linesFingerprint; }
    public int getPlannedDeliveryBatches() { return plannedDeliveryBatches; }
    public int getCartons() { return cartons; }
    public BigDecimal getVolumeM3() { return volumeM3; }
    public BigDecimal getWeightKg() { return weightKg; }
    public JsonNode getMissing() { return missing; }
    public JsonNode getWholeVehicles() { return wholeVehicles; }
    public JsonNode getPerBatchVehicles() { return perBatchVehicles; }
    public UUID getComputedBy() { return computedBy; }
    public Instant getComputedAt() { return computedAt; }
    public Instant getCreatedAt() { return createdAt; }
}
