package com.stockflow.order.internal.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * {@code ordering.quote_line_removal} (flow audit 2026-12-03 §6): an order line a supplementary quote removes. Like a
 * fee line it has no version or audit columns: written whole with its quote, by cascade, and never changed after.
 */
@Entity
@Table(name = "quote_line_removal", schema = "ordering")
public class QuoteLineRemovalJpaEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "quote_id", nullable = false, updatable = false)
    private QuoteJpaEntity quote;

    @Column(name = "order_line_id", updatable = false)
    private UUID orderLineId;

    @Column(name = "sku", nullable = false, length = 64, updatable = false)
    private String sku;

    @Column(name = "cartons_before", nullable = false, updatable = false)
    private int cartonsBefore;

    @Column(name = "unit_price_before", nullable = false, precision = 19, scale = 4, updatable = false)
    private BigDecimal unitPriceBefore;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected QuoteLineRemovalJpaEntity() {
    }

    public QuoteLineRemovalJpaEntity(UUID id, UUID orderLineId, String sku, int cartonsBefore,
                                     BigDecimal unitPriceBefore, Instant createdAt) {
        this.id = id;
        this.orderLineId = orderLineId;
        this.sku = sku;
        this.cartonsBefore = cartonsBefore;
        this.unitPriceBefore = unitPriceBefore;
        this.createdAt = createdAt;
    }

    void attachTo(QuoteJpaEntity owner) {
        this.quote = owner;
    }

    public UUID getId() { return id; }
    public UUID getOrderLineId() { return orderLineId; }
    public String getSku() { return sku; }
    public int getCartonsBefore() { return cartonsBefore; }
    public BigDecimal getUnitPriceBefore() { return unitPriceBefore; }
}
