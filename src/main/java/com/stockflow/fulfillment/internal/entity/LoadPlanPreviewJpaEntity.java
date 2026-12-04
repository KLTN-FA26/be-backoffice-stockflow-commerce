package com.stockflow.fulfillment.internal.entity;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockflow.fulfillment.internal.domain.LoadPlanPreviewKind;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.util.UUID;

/**
 * {@code fulfillment.load_plan_preview} (V20270222000700; XEP-THU): the planner's answer to a calculation the
 * dispatcher has seen but not saved, kept until it is accepted, discarded or expires. Written once and then only
 * deleted, so every column is insert-only. The JSON columns hold the service's own records
 * ({@code LoadPlanPreviewStore.StoredPreview}, {@code StoredInputs}); the service reads and writes them.
 * {@link Persistable} with an explicit new flag: with an assigned key and no version Spring Data would otherwise merge.
 */
@Entity
@Table(name = "load_plan_preview", schema = "fulfillment")
public class LoadPlanPreviewJpaEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "load_plan_id", nullable = false, updatable = false) private UUID loadPlanId;
    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false, updatable = false, length = 24) private LoadPlanPreviewKind kind;
    @Column(name = "vehicle_seq", updatable = false) private Integer vehicleSeq;
    @Column(name = "base_version", nullable = false, updatable = false) private long baseVersion;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "inputs", updatable = false, columnDefinition = "jsonb") private JsonNode inputs;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "result", nullable = false, updatable = false, columnDefinition = "jsonb") private JsonNode result;
    @Column(name = "created_by", nullable = false, updatable = false) private UUID createdBy;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;
    @Column(name = "expires_at", nullable = false, updatable = false) private Instant expiresAt;

    @Transient
    private boolean fresh;

    protected LoadPlanPreviewJpaEntity() {
    }

    public LoadPlanPreviewJpaEntity(UUID id, UUID loadPlanId, LoadPlanPreviewKind kind, Integer vehicleSeq,
                                    long baseVersion, JsonNode inputs, JsonNode result, UUID createdBy,
                                    Instant createdAt, Instant expiresAt) {
        if ((kind == LoadPlanPreviewKind.VEHICLE) != (vehicleSeq != null)) {
            throw new IllegalArgumentException("A vehicle preview names its vehicle, no other does (ck_load_plan_preview_vehicle)");
        }
        if ((kind == LoadPlanPreviewKind.PLAN_WITH_INPUTS) != (inputs != null)) {
            throw new IllegalArgumentException("A preview with inputs carries them, no other does (ck_load_plan_preview_inputs)");
        }
        this.id = id;
        this.loadPlanId = loadPlanId;
        this.kind = kind;
        this.vehicleSeq = vehicleSeq;
        this.baseVersion = baseVersion;
        this.inputs = inputs;
        this.result = result;
        this.createdBy = createdBy;
        this.createdAt = createdAt;
        this.expiresAt = expiresAt;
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

    public UUID getLoadPlanId() { return loadPlanId; }
    public LoadPlanPreviewKind getKind() { return kind; }
    public Integer getVehicleSeq() { return vehicleSeq; }
    public long getBaseVersion() { return baseVersion; }
    public JsonNode getInputs() { return inputs; }
    public JsonNode getResult() { return result; }
    public UUID getCreatedBy() { return createdBy; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getExpiresAt() { return expiresAt; }
}
