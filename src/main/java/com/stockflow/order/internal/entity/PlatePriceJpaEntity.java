package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * {@code ordering.plate_price}: the price of one plate of a print method, for every print product type
 * ({@code print_product_type_id} null) or for one. What a row is for never changes ({@code tg_plate_price_key_frozen});
 * one row per method and type ({@code uk_plate_price_key}).
 */
@Entity
@Table(name = "plate_price", schema = "ordering")
public class PlatePriceJpaEntity extends BaseEntity {

    @Column(name = "method_code", nullable = false, updatable = false, length = 32) private String methodCode;
    @Column(name = "print_product_type_id", updatable = false) private UUID printProductTypeId;
    @Column(name = "unit_price", nullable = false, precision = 19, scale = 0) private BigDecimal unitPrice;
    @Column(name = "updated_by", nullable = false) private UUID updatedBy;

    protected PlatePriceJpaEntity() {
    }

    public PlatePriceJpaEntity(UUID id, String methodCode, UUID printProductTypeId, BigDecimal unitPrice,
                               UUID updatedBy) {
        super(id);
        this.methodCode = methodCode;
        this.printProductTypeId = printProductTypeId;
        this.unitPrice = unitPrice;
        this.updatedBy = updatedBy;
    }

    /** The new price; the version moves at flush. */
    public void apply(BigDecimal unitPrice, UUID updatedBy) {
        this.unitPrice = unitPrice;
        this.updatedBy = updatedBy;
    }

    public String getMethodCode() { return methodCode; }
    public UUID getPrintProductTypeId() { return printProductTypeId; }
    public BigDecimal getUnitPrice() { return unitPrice; }
    public UUID getUpdatedBy() { return updatedBy; }
}
