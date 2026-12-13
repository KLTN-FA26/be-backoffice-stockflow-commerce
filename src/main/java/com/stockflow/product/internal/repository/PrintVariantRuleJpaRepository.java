package com.stockflow.product.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.product.internal.entity.PrintVariantRuleJpaEntity;

import java.util.List;
import java.util.UUID;

/** Spring Data repository for {@link PrintVariantRuleJpaEntity}. */
public interface PrintVariantRuleJpaRepository extends BaseJpaRepository<PrintVariantRuleJpaEntity> {

    List<PrintVariantRuleJpaEntity> findByVariantIdOrderByPrintMethodIdAscLayoutAsc(UUID variantId);
}
