package com.stockflow.product.internal.domain;

import com.stockflow.common.domain.AggregateRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Persistence port for {@link PrintVariantRule}. */
public interface PrintVariantRuleRepository extends AggregateRepository<PrintVariantRule, UUID> {

    /** A variant's exceptions, over {@code uk_print_variant_rules_cell}. */
    List<PrintVariantRule> findByVariant(UUID variantId);

    /** The exceptions of several variants, in one statement. */
    List<PrintVariantRule> findByVariants(Collection<UUID> variantIds);

    /** The exceptions of one print method, over {@code ix_print_variant_rules_method}. */
    List<PrintVariantRule> findByMethod(UUID printMethodId);

    /** Every exception. */
    List<PrintVariantRule> findAll();

    /** The exception of one cell ({@code uk_print_variant_rules_cell}). */
    Optional<PrintVariantRule> findCell(UUID variantId, UUID printMethodId, PrintLayout layout);

    void delete(PrintVariantRule rule);
}
