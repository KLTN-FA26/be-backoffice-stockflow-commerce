package com.stockflow.product.internal.domain;

import com.stockflow.common.domain.AggregateRepository;

import java.util.List;
import java.util.UUID;

/** Persistence port for {@link PrintVariantRule}. */
public interface PrintVariantRuleRepository extends AggregateRepository<PrintVariantRule, UUID> {

    /** A variant's exceptions, over {@code uk_print_variant_rules_cell}. */
    List<PrintVariantRule> findByVariant(UUID variantId);

    void delete(PrintVariantRule rule);
}
