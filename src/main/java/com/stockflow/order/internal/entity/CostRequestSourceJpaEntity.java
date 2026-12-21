package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * {@code ordering.cost_request_source} (V20270420000300; ADR-0021): one reason a pricing request is open and the carton
 * counts it asks. Only {@code cartons} changes freely; {@code quote_id} and {@code withdrawn_at} are written once
 * ({@code tg_cost_request_source_immutable}), and what kind of source it is and whom it names never change.
 */
@Entity
@Table(name = "cost_request_source", schema = "ordering")
public class CostRequestSourceJpaEntity extends BaseEntity {

    @Column(name = "cost_request_id", nullable = false, updatable = false) private UUID costRequestId;
    @Column(name = "kind", nullable = false, updatable = false, length = 16) private String kind;
    @Column(name = "quote_request_id", updatable = false) private UUID quoteRequestId;
    @Column(name = "quote_id") private UUID quoteId;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "cartons", nullable = false, columnDefinition = "integer[]")
    private Integer[] cartons;

    @Column(name = "requested_by", updatable = false) private UUID requestedBy;
    @Column(name = "requested_at", nullable = false, updatable = false) private Instant requestedAt;
    @Column(name = "withdrawn_at") private Instant withdrawnAt;

    protected CostRequestSourceJpaEntity() {
    }

    public CostRequestSourceJpaEntity(UUID id, UUID costRequestId, String kind, UUID quoteRequestId, UUID quoteId,
                                      List<Integer> cartons, UUID requestedBy, Instant requestedAt) {
        super(id);
        this.costRequestId = costRequestId;
        this.kind = kind;
        this.quoteRequestId = quoteRequestId;
        this.quoteId = quoteId;
        this.cartons = cartons.toArray(Integer[]::new);
        this.requestedBy = requestedBy;
        this.requestedAt = requestedAt;
    }

    /**
     * What a source may change: its cartons (only written when they differ, so an unchanged source is not updated), the
     * quote drawn from its quote request and its withdrawal.
     */
    public void apply(List<Integer> cartons, UUID quoteId, Instant withdrawnAt) {
        Integer[] next = cartons.toArray(Integer[]::new);
        if (!Arrays.equals(this.cartons, next)) {
            this.cartons = next;
        }
        this.quoteId = quoteId;
        this.withdrawnAt = withdrawnAt;
    }

    public UUID getCostRequestId() { return costRequestId; }
    public String getKind() { return kind; }
    public UUID getQuoteRequestId() { return quoteRequestId; }
    public UUID getQuoteId() { return quoteId; }
    public List<Integer> getCartons() { return cartons == null ? List.of() : List.of(cartons); }
    public UUID getRequestedBy() { return requestedBy; }
    public Instant getRequestedAt() { return requestedAt; }
    public Instant getWithdrawnAt() { return withdrawnAt; }
}
