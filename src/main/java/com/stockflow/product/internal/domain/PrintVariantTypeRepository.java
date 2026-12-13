package com.stockflow.product.internal.domain;

import com.stockflow.common.domain.AggregateRepository;

import java.util.Optional;
import java.util.UUID;

/** Persistence port for {@link PrintVariantType}. */
public interface PrintVariantTypeRepository extends AggregateRepository<PrintVariantType, UUID> {

    /** The manual type of a variant; empty is the automatic match. */
    Optional<PrintVariantType> findByVariant(UUID variantId);

    /** Back to the automatic match. */
    void delete(PrintVariantType choice);
}
