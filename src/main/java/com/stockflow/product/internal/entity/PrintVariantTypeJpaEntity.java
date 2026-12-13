package com.stockflow.product.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.util.UUID;

/**
 * JPA mapping of a variant put in a print product type by hand (table {@code product.print_variant_types}). One row
 * per variant ({@code uk_print_variant_types_variant}); no row is the automatic match.
 */
@Entity
@Table(name = "print_variant_types", schema = "product")
public class PrintVariantTypeJpaEntity extends BaseEntity {

    @Column(name = "variant_id", nullable = false, updatable = false)
    private UUID variantId;

    @Column(name = "print_product_type_id", nullable = false)
    private UUID printProductTypeId;

    protected PrintVariantTypeJpaEntity() {
    }

    public PrintVariantTypeJpaEntity(UUID id, UUID variantId) {
        super(id);
        this.variantId = variantId;
    }

    public void apply(UUID printProductTypeId) {
        this.printProductTypeId = printProductTypeId;
    }

    public UUID getVariantId() { return variantId; }
    public UUID getPrintProductTypeId() { return printProductTypeId; }
}
