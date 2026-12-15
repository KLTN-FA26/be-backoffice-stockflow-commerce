package com.stockflow.product.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.entity.PrintVariantRuleJpaEntity;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Spring Data repository for {@link PrintVariantRuleJpaEntity}. */
public interface PrintVariantRuleJpaRepository extends BaseJpaRepository<PrintVariantRuleJpaEntity> {

    List<PrintVariantRuleJpaEntity> findByVariantIdOrderByPrintMethodIdAscLayoutAsc(UUID variantId);

    List<PrintVariantRuleJpaEntity> findByVariantIdIn(Collection<UUID> variantIds);

    List<PrintVariantRuleJpaEntity> findByPrintMethodIdOrderByVariantIdAscLayoutAsc(UUID printMethodId);

    Optional<PrintVariantRuleJpaEntity> findByVariantIdAndPrintMethodIdAndLayout(UUID variantId, UUID printMethodId,
                                                                                  PrintLayout layout);
}
