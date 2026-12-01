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
 * {@code ordering.delivery_failure_fee_suggestion} (WF-05 redelivery spec §3.9, D58 (4)): what the system suggested
 * Sales charge to deliver again the goods of a delivery failure case. Append-only in the table
 * ({@code tg_delivery_failure_fee_suggestion_append_only}), so every column is insert-only here and Hibernate never
 * writes an UPDATE the trigger would refuse.
 *
 * <p>{@code basis} is the service's own shape: the cartons measured and the vehicle options each estimate answered, so
 * "why was this suggested" stays answerable after vehicle prices change.</p>
 *
 * <p>{@link Persistable} with an explicit new flag: with an assigned key and no version Spring Data would otherwise
 * merge - a SELECT before every INSERT.</p>
 */
@Entity
@Table(name = "delivery_failure_fee_suggestion", schema = "ordering")
public class DeliveryFailureFeeSuggestionJpaEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "case_id", nullable = false, updatable = false) private UUID caseId;
    @Column(name = "mode", nullable = false, updatable = false, length = 16) private String mode;
    @Column(name = "travels_with_batch_id", updatable = false) private UUID travelsWithBatchId;
    @Column(name = "amount", updatable = false, precision = 19, scale = 4) private BigDecimal amount;
    @Column(name = "currency", updatable = false, length = 3) private String currency;
    @Column(name = "source", nullable = false, updatable = false, length = 32) private String source;
    @Column(name = "not_priced_because", updatable = false, length = 32) private String notPricedBecause;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "basis", nullable = false, updatable = false, columnDefinition = "jsonb")
    private JsonNode basis;
    @Column(name = "computed_by", nullable = false, updatable = false) private UUID computedBy;
    @Column(name = "computed_at", nullable = false, updatable = false) private Instant computedAt;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    @Transient
    private boolean fresh;

    protected DeliveryFailureFeeSuggestionJpaEntity() {
    }

    public DeliveryFailureFeeSuggestionJpaEntity(UUID id, UUID caseId, String mode, UUID travelsWithBatchId,
                                                 BigDecimal amount, String currency, String source,
                                                 String notPricedBecause, JsonNode basis, UUID computedBy,
                                                 Instant computedAt) {
        this.id = id;
        this.caseId = caseId;
        this.mode = mode;
        this.travelsWithBatchId = travelsWithBatchId;
        this.amount = amount;
        this.currency = currency;
        this.source = source;
        this.notPricedBecause = notPricedBecause;
        this.basis = basis;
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

    public UUID getCaseId() { return caseId; }
    public String getMode() { return mode; }
    public UUID getTravelsWithBatchId() { return travelsWithBatchId; }
    public BigDecimal getAmount() { return amount; }
    public String getCurrency() { return currency; }
    public String getSource() { return source; }
    public String getNotPricedBecause() { return notPricedBecause; }
    public JsonNode getBasis() { return basis; }
    public UUID getComputedBy() { return computedBy; }
    public Instant getComputedAt() { return computedAt; }
    public Instant getCreatedAt() { return createdAt; }
}
