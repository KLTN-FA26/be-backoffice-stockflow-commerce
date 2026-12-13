package com.stockflow.product.internal.domain;

import com.stockflow.common.domain.AggregateRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Persistence port for {@link PrintMethod}, loaded and saved with its matrix cells. */
public interface PrintMethodRepository extends AggregateRepository<PrintMethod, UUID> {

    Optional<PrintMethod> findByCode(String code);

    /**
     * The method with its cells, its row locked ({@code FOR UPDATE}) until the transaction ends: one admin "Save" at a
     * time, so the version it was based on is still the stored one when it is written.
     */
    Optional<PrintMethod> findForUpdate(UUID id);

    /** Every method, ACTIVE and INACTIVE, in display order ({@code sort_order}, then code). */
    List<PrintMethod> findAll();

    boolean existsByCode(String code);

    /** Whether another method has this name in any case ({@code uk_print_methods_name}). */
    boolean nameTaken(String name, UUID excludingId);

    /**
     * Saves the method with its cells. The version moves on every save, a change of cells alone included: a cell is
     * not the method's row, and a second editor holding the old version must not overwrite the matrix silently.
     *
     * @throws com.stockflow.common.error.BusinessException {@code PRINT_METHOD_CODE_TAKEN},
     *         {@code PRINT_METHOD_NAME_TAKEN} when another method won the race to the unique key
     */
    @Override
    PrintMethod save(PrintMethod method);
}
