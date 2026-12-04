package com.stockflow.fulfillment.internal.entity;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.util.UUID;

/**
 * An advisory load estimate (table {@code fulfillment.load_estimate}; SCRUM-287 PR EST, LP2-1), of a whole order or of
 * one of its delivery batches (HOP-DONG-API-2 LE: one CURRENT per order and batch, {@code uk_load_estimate_current}). Written once and then
 * only superseded: what was estimated - lines, layout, warnings, the lines left out - never changes, so a superseded estimate still shows
 * what the warehouse manager saw. The JSON columns hold the API's own shapes; the service reads and writes them.
 */
@Entity
@Table(name = "load_estimate", schema = "fulfillment")
public class LoadEstimateJpaEntity extends BaseEntity {

    public static final String CURRENT = "CURRENT";
    public static final String SUPERSEDED = "SUPERSEDED";

    @Column(name = "source_type", nullable = false, updatable = false, length = 16) private String sourceType;
    @Column(name = "source_id", nullable = false, updatable = false) private UUID sourceId;
    @Column(name = "warehouse_id", updatable = false) private UUID warehouseId;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "vehicle_type_ids", nullable = false, updatable = false, columnDefinition = "jsonb")
    private JsonNode vehicleTypeIds;
    @Column(name = "mode", nullable = false, updatable = false, length = 20) private String mode;
    @Column(name = "status", nullable = false, length = 16) private String status;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "lines", nullable = false, updatable = false, columnDefinition = "jsonb")
    private JsonNode lines;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "layout", nullable = false, updatable = false, columnDefinition = "jsonb")
    private JsonNode layout;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "warnings", nullable = false, updatable = false, columnDefinition = "jsonb")
    private JsonNode warnings;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "missing", nullable = false, updatable = false, columnDefinition = "jsonb")
    private JsonNode missing;
    @Column(name = "incomplete", nullable = false, updatable = false) private boolean incomplete;
    /** The delivery batch estimated (HOP-DONG-API-2 LE), null for the whole order; with its place in the schedule. */
    @Column(name = "delivery_batch_id", updatable = false) private UUID deliveryBatchId;
    @Column(name = "delivery_batch_seq", updatable = false) private Short deliveryBatchSeq;

    protected LoadEstimateJpaEntity() {
    }

    /** An estimate of the whole order. */
    public LoadEstimateJpaEntity(UUID id, String sourceType, UUID sourceId, UUID warehouseId, JsonNode vehicleTypeIds,
                                 String mode, JsonNode lines, JsonNode layout, JsonNode warnings,
                                 JsonNode missing) {
        this(id, sourceType, sourceId, null, null, warehouseId, vehicleTypeIds, mode, lines, layout, warnings, missing);
    }

    /** An estimate of delivery batch {@code deliveryBatchId} (number {@code deliveryBatchSeq}), or of the whole order. */
    public LoadEstimateJpaEntity(UUID id, String sourceType, UUID sourceId, UUID deliveryBatchId,
                                 Integer deliveryBatchSeq, UUID warehouseId, JsonNode vehicleTypeIds, String mode,
                                 JsonNode lines, JsonNode layout, JsonNode warnings, JsonNode missing) {
        super(id);
        if ((deliveryBatchId == null) != (deliveryBatchSeq == null)) {
            throw new IllegalArgumentException("A batch estimate names its batch and its place (ck_load_estimate_batch)");
        }
        this.deliveryBatchId = deliveryBatchId;
        this.deliveryBatchSeq = deliveryBatchSeq == null ? null : deliveryBatchSeq.shortValue();
        this.sourceType = sourceType;
        this.sourceId = sourceId;
        this.warehouseId = warehouseId;
        this.vehicleTypeIds = vehicleTypeIds;
        this.mode = mode;
        this.status = CURRENT;
        this.lines = lines;
        this.layout = layout;
        this.warnings = warnings;
        this.missing = missing;
        this.incomplete = missing != null && !missing.isEmpty();
    }

    /** A newer estimate of the same source replaced this one. */
    public void supersede() {
        this.status = SUPERSEDED;
    }

    public String getSourceType() { return sourceType; }
    public UUID getSourceId() { return sourceId; }
    public UUID getWarehouseId() { return warehouseId; }
    public JsonNode getVehicleTypeIds() { return vehicleTypeIds; }
    public String getMode() { return mode; }
    public String getStatus() { return status; }
    public JsonNode getLines() { return lines; }
    public JsonNode getLayout() { return layout; }
    public JsonNode getWarnings() { return warnings; }
    public JsonNode getMissing() { return missing; }
    public boolean isIncomplete() { return incomplete; }
    public UUID getDeliveryBatchId() { return deliveryBatchId; }
    public Integer getDeliveryBatchSeq() { return deliveryBatchSeq == null ? null : deliveryBatchSeq.intValue(); }
}
