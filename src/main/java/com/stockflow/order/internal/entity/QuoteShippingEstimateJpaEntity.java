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
    /** Migration ordering_quote_shipping_budget_estimate: the vehicle estimate of role screens wave 2 (every row before), whole quote and even batch. */
    public static final String VEHICLES = "VEHICLES";
    /**
     * Migration ordering_quote_shipping_budget_estimate (VC-4, VC-5): the per-batch vehicle budget estimate a quote was
     * sent with until 2026-12-05. Read only: rows of it stay as history, none is written any more.
     */
    public static final String BUDGET = "BUDGET";
    /**
     * Migration ordering_drop_vehicle_budget (owner decision 2026-12-05): the estimate a quote is sent with since - the
     * cartons per batch and the shipping fee by distance band x m3, no vehicle and no budget.
     */
    public static final String DISTANCE = "DISTANCE";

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
    @Column(name = "method", nullable = false, updatable = false, length = 16) private String method = VEHICLES;
    @Column(name = "origin_warehouse_id", updatable = false) private UUID originWarehouseId;
    @Column(name = "delivery_province_code", updatable = false, length = 20) private String deliveryProvinceCode;
    // route_kind, contingency_percent, status, not_priced_reason, estimated_cost, budget and batches are the vehicle
    // budget's: only BUDGET rows written before 2026-12-05 hold them, nothing reads them, and a row written now leaves
    // them null (ck_quote_shipping_estimate_budget_shape), so they are not mapped.
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "line_budgets", updatable = false, columnDefinition = "jsonb")
    private JsonNode lineBudgets;
    @Column(name = "shipping_fee", updatable = false, precision = 19, scale = 4) private BigDecimal shippingFee;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "surcharges", updatable = false, columnDefinition = "jsonb")
    private JsonNode surcharges;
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

    /**
     * The route and lines of a {@link #DISTANCE} row, set once, before the row is written; the row is append-only.
     * {@code shippingFee} and {@code surcharges} only on a SENT row. The vehicle budget's columns stay null
     * ({@code ck_quote_shipping_estimate_budget_shape}).
     */
    public QuoteShippingEstimateJpaEntity distance(UUID originWarehouseId, String deliveryProvinceCode,
                                                   JsonNode lineBudgets, BigDecimal shippingFee, JsonNode surcharges) {
        if (!fresh) {
            throw new IllegalStateException("An estimate row is written once");
        }
        this.method = DISTANCE;
        this.originWarehouseId = originWarehouseId;
        this.deliveryProvinceCode = deliveryProvinceCode;
        this.lineBudgets = lineBudgets;
        this.shippingFee = shippingFee;
        this.surcharges = surcharges;
        return this;
    }

    /**
     * The shipping fee by distance of a {@link #DISTANCE} row (pricing plan 2026-12-03 section 2; a {@link #BUDGET} row
     * written before kept it too): the policy version it was priced under, why not when it was not, the km, the band,
     * the batches and their fee. Set once, before the row is written, as {@link #distance} is.
     */
    public QuoteShippingEstimateJpaEntity freight(UUID policyId, Integer policyVersion, String status, BigDecimal km,
                                                  String bandCode, JsonNode batches, BigDecimal fee) {
        if (!fresh) {
            throw new IllegalStateException("An estimate row is written once");
        }
        this.freightPolicyId = policyId;
        this.freightPolicyVersion = policyVersion;
        this.freightStatus = status;
        this.freightKm = km;
        this.freightBandCode = bandCode;
        this.freightBatches = batches;
        this.freightFee = fee;
        return this;
    }

    @Column(name = "freight_policy_id", updatable = false) private UUID freightPolicyId;
    @Column(name = "freight_policy_version", updatable = false) private Integer freightPolicyVersion;
    @Column(name = "freight_status", updatable = false, length = 20) private String freightStatus;
    @Column(name = "freight_km", updatable = false, precision = 6, scale = 1) private BigDecimal freightKm;
    @Column(name = "freight_band_code", updatable = false, length = 10) private String freightBandCode;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "freight_batches", updatable = false, columnDefinition = "jsonb")
    private JsonNode freightBatches;
    @Column(name = "freight_fee", updatable = false, precision = 19, scale = 4) private BigDecimal freightFee;

    public UUID getFreightPolicyId() { return freightPolicyId; }
    public Integer getFreightPolicyVersion() { return freightPolicyVersion; }
    public String getFreightStatus() { return freightStatus; }
    public BigDecimal getFreightKm() { return freightKm; }
    public String getFreightBandCode() { return freightBandCode; }
    public JsonNode getFreightBatches() { return freightBatches; }
    public BigDecimal getFreightFee() { return freightFee; }

    /**
     * Pricing round 2 item 9: the departure point the distance was asked from - {@code lat,lng} of the warehouse's
     * freight origin, or {@code none} when it had none - so an origin set since (or reset by a migration; it is never
     * moved, owner decision 2026-12-04) makes the estimate stale. Null on a
     * row written before (not held to it). Set once, before the row is written.
     */
    @Column(name = "freight_origin_key", updatable = false, length = 40) private String freightOriginKey;

    public QuoteShippingEstimateJpaEntity freightOrigin(String originKey) {
        if (!fresh) {
            throw new IllegalStateException("An estimate row is written once");
        }
        this.freightOriginKey = originKey;
        return this;
    }

    public String getFreightOriginKey() { return freightOriginKey; }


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
    public String getMethod() { return method; }
    public UUID getOriginWarehouseId() { return originWarehouseId; }
    public String getDeliveryProvinceCode() { return deliveryProvinceCode; }
    public JsonNode getLineBudgets() { return lineBudgets; }
    public BigDecimal getShippingFee() { return shippingFee; }
    public JsonNode getSurcharges() { return surcharges; }
}
