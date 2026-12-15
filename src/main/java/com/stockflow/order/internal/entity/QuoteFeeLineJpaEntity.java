package com.stockflow.order.internal.entity;

import com.stockflow.order.api.FeeKind;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * {@code ordering.quote_fee_line} (4B-3): a fee line of a quote. Like a quote line it has no version or audit columns
 * of its own: it changes only with its quote, persisted by cascade.
 */
@Entity
@Table(name = "quote_fee_line", schema = "ordering")
public class QuoteFeeLineJpaEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "quote_id", nullable = false, updatable = false)
    private QuoteJpaEntity quote;

    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false, length = 16)
    private FeeKind kind;

    @Column(name = "sku", length = 64)
    private String sku;

    @Column(name = "amount", precision = 19, scale = 4)
    private BigDecimal amount;

    @Column(name = "tax_class", length = 16)
    private String taxClass;

    @Column(name = "tax_rate", precision = 5, scale = 2)
    private BigDecimal taxRate;

    /** B2.5 (THIET-KE c.13): the plate set a plate fee is charged for, taken at sending; all five or none. */
    @Column(name = "plate_set_id")
    private UUID plateSetId;

    @Column(name = "plate_cause", length = 24)
    private String plateCause;

    @Column(name = "plate_cost", precision = 19, scale = 0)
    private BigDecimal plateCost;

    @Column(name = "plate_floor", precision = 19, scale = 0)
    private BigDecimal plateFloor;

    @Column(name = "price_zone", length = 24)
    private String priceZone;

    protected QuoteFeeLineJpaEntity() {
    }

    public QuoteFeeLineJpaEntity(UUID id) {
        this.id = id;
    }

    void attachTo(QuoteJpaEntity owner) {
        this.quote = owner;
    }

    public void apply(FeeKind kind, String sku, BigDecimal amount, String taxClass, BigDecimal taxRate) {
        this.kind = kind;
        this.sku = sku;
        this.amount = amount;
        this.taxClass = taxClass;
        this.taxRate = taxRate;
    }

    /** B2.5: the plate charge as sent, or none (all five columns together, ck_quote_fee_line_plate). */
    public void applyPlate(UUID plateSetId, String plateCause, BigDecimal plateCost, String priceZone) {
        this.plateSetId = plateSetId;
        this.plateCause = plateCause;
        this.plateCost = plateCost;
        this.plateFloor = plateCost;
        this.priceZone = priceZone;
    }

    public UUID getId() { return id; }
    public UUID getPlateSetId() { return plateSetId; }
    public String getPlateCause() { return plateCause; }
    public BigDecimal getPlateCost() { return plateCost; }
    public String getPriceZone() { return priceZone; }
    public FeeKind getKind() { return kind; }
    public String getSku() { return sku; }
    public BigDecimal getAmount() { return amount; }
    public String getTaxClass() { return taxClass; }
    public BigDecimal getTaxRate() { return taxRate; }
}
