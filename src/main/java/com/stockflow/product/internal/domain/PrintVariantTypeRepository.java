package com.stockflow.product.internal.domain;

import com.stockflow.common.domain.AggregateRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Persistence port for {@link PrintVariantType}. */
public interface PrintVariantTypeRepository extends AggregateRepository<PrintVariantType, UUID> {

    /** The manual type of a variant; empty is the automatic match. */
    Optional<PrintVariantType> findByVariant(UUID variantId);

    /** The manual types of several variants, in one statement. */
    List<PrintVariantType> findByVariants(Collection<UUID> variantIds);

    /** Every manual type. */
    List<PrintVariantType> findAll();

    /** Back to the automatic match. */
    void delete(PrintVariantType choice);
}
