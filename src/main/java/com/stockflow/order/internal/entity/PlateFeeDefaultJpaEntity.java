package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * {@code ordering.plate_fee_default} (V20270303000200; pricing plan 2026-12-03 section 3): one default plate fee, by
 * product (null: every product) and print colours (null: any). The key - product and colours - never changes once
 * written: a different key is another row ({@code uk_plate_fee_default_key}), so only the amount and the VAT rate are
 * updatable.
 */
@Entity
@Table(name = "plate_fee_default", schema = "ordering")
public class PlateFeeDefaultJpaEntity extends BaseEntity {

    @Column(name = "product_id", updatable = false)
    private UUID productId;

    @Column(name = "colour_count", updatable = false)
    private Short colourCount;

    @Column(name = "amount", nullable = false, precision = 19, scale = 4)
    private BigDecimal amount;

    @Column(name = "tax_rate", precision = 5, scale = 2)
    private BigDecimal taxRate;

    @Column(name = "updated_by", nullable = false)
    private UUID updatedBy;

    protected PlateFeeDefaultJpaEntity() {
    }

    public PlateFeeDefaultJpaEntity(UUID id, UUID productId, Integer colourCount, BigDecimal amount,
                                    BigDecimal taxRate, UUID updatedBy) {
        super(id);
        this.productId = productId;
        this.colourCount = colourCount == null ? null : colourCount.shortValue();
        this.amount = amount;
        this.taxRate = taxRate;
        this.updatedBy = updatedBy;
    }

    /** The new amount and rate and who set them; the version moves at flush. */
    public void apply(BigDecimal amount, BigDecimal taxRate, UUID by) {
        this.amount = amount;
        this.taxRate = taxRate;
        this.updatedBy = by;
    }

    public UUID getProductId() { return productId; }
    public Integer getColourCount() { return colourCount == null ? null : colourCount.intValue(); }
    public BigDecimal getAmount() { return amount; }
    public BigDecimal getTaxRate() { return taxRate; }
    public UUID getUpdatedBy() { return updatedBy; }
}
