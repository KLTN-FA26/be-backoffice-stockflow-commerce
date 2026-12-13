package com.stockflow.product.internal.domain;

import com.stockflow.common.domain.AggregateRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Persistence port for {@link PrintMethod}, loaded and saved with its matrix cells. */
public interface PrintMethodRepository extends AggregateRepository<PrintMethod, UUID> {

    Optional<PrintMethod> findByCode(String code);

    /** Every method, ACTIVE and INACTIVE, in display order ({@code sort_order}, then code). */
    List<PrintMethod> findAll();

    boolean existsByCode(String code);

    /** Whether another method has this name in any case ({@code uk_print_methods_name}). */
    boolean nameTaken(String name, UUID excludingId);
}
