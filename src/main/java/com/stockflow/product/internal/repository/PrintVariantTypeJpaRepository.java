package com.stockflow.product.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.product.internal.entity.PrintVariantTypeJpaEntity;

import java.util.Optional;
import java.util.UUID;

/** Spring Data repository for {@link PrintVariantTypeJpaEntity}. */
public interface PrintVariantTypeJpaRepository extends BaseJpaRepository<PrintVariantTypeJpaEntity> {

    Optional<PrintVariantTypeJpaEntity> findByVariantId(UUID variantId);
}
