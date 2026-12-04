package com.stockflow.product.internal.repository;

import com.stockflow.common.error.ConflictException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.product.api.ProductStatus;
import com.stockflow.product.internal.domain.ProductAttributeSet;
import com.stockflow.product.internal.domain.ProductAttributeSetRepository;
import com.stockflow.product.internal.entity.ProductAttributeJpaEntity;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Implements the {@link ProductAttributeSetRepository} port. Loading is one statement, the rows with
 * their options; a descriptive attribute's values are each variant's own
 * ({@link VariantDescriptiveValueRepository}).
 *
 * <p>Saving is in two flushed phases (see {@link ProductAttributeSetPersistenceMapper}) as a
 * defensive measure: Hibernate runs inserts before deletes, so a save in which an attribute leaves
 * one role and enters the other would insert its new row while the old one still holds
 * {@code uk_product_attributes_pair}. Both flushes go through the Spring Data repository so a
 * database exception arrives translated.</p>
 */
@Repository
class ProductAttributeSetRepositoryAdapter implements ProductAttributeSetRepository {

    private static final String OPTION_IN_USE_CONSTRAINT = "fk_variant_attribute_values_option";

    private final ProductAttributeJpaRepository jpa;

    ProductAttributeSetRepositoryAdapter(ProductAttributeJpaRepository jpa) {
        this.jpa = jpa;
    }

    @Override
    public ProductAttributeSet load(UUID productId, ProductStatus status) {
        return ProductAttributeSetPersistenceMapper.toDomain(productId, status, rows(productId));
    }

    @Override
    public ProductAttributeSet save(ProductAttributeSet set) {
        List<ProductAttributeJpaEntity> rows = rows(set.productId());
        List<ProductAttributeJpaEntity> gone = ProductAttributeSetPersistenceMapper.removeDropped(set, rows);
        gone.forEach(jpa::delete);
        flush();
        List<ProductAttributeJpaEntity> kept = rows.stream().filter(r -> !gone.contains(r)).toList();
        ProductAttributeSetPersistenceMapper.applyKept(set, kept, jpa);
        flush();
        return load(set.productId(), set.status());
    }

    @Override
    public Set<UUID> valueIdsUsedByVariants(UUID productId) {
        return jpa.valueIdsUsedByVariants(productId);
    }

    private List<ProductAttributeJpaEntity> rows(UUID productId) {
        return jpa.findWithOptionsByProductId(productId);
    }

    /**
     * A violation of {@code fk_variant_attribute_values_option} is an option a variant started using
     * after the service checked (the variant row references the option, RESTRICT); the service's check
     * is the ordinary path, this is the net for the race. Any other violation is not ours to name and
     * reaches the global handler.
     */
    private void flush() {
        try {
            jpa.flush();
        } catch (DataIntegrityViolationException ex) {
            if (ConstraintViolations.isViolationOf(ex, OPTION_IN_USE_CONSTRAINT)) {
                throw new ConflictException(ErrorCode.ATTRIBUTE_IN_USE,
                        "A variant of this product uses a value that was removed");
            }
            throw ex;
        }
    }
}
