package com.stockflow.product.internal.domain;

import com.stockflow.common.domain.AggregateRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Persistence port for {@link PrintProductType}, loaded and saved with its materials. */
public interface PrintProductTypeRepository extends AggregateRepository<PrintProductType, UUID> {

    /** Every type, ACTIVE and INACTIVE, in display order ({@code sort_order}, then code). */
    List<PrintProductType> findAll();

    /** The type with its materials, its row locked ({@code FOR UPDATE}) until the transaction ends. */
    Optional<PrintProductType> findForUpdate(UUID id);

    boolean existsByCode(String code);

    /** Whether another type has this name in any case ({@code uk_print_product_types_name}). */
    boolean nameTaken(String name, UUID excludingId);

    /**
     * The code of the ACTIVE type other than {@code excludingId} that already takes {@code material} for
     * {@code shape}: saving or re-activating a type with it would make the automatic match ambiguous
     * ({@code uk_print_product_type_materials_active}).
     */
    Optional<String> activeTypeTaking(PrintShape shape, String material, UUID excludingId);
}
