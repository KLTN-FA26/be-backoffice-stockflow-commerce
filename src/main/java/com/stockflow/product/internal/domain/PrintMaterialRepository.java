package com.stockflow.product.internal.domain;

import com.stockflow.common.domain.AggregateRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Persistence port for {@link PrintMaterial}. */
public interface PrintMaterialRepository extends AggregateRepository<PrintMaterial, UUID> {

    /** Every material, ACTIVE and INACTIVE, in display order ({@code sort_order}, then code). */
    List<PrintMaterial> findAll();

    Optional<PrintMaterial> findByCode(String code);

    /** The material, its row locked ({@code FOR UPDATE}) until the transaction ends. */
    Optional<PrintMaterial> findForUpdate(UUID id);

    boolean existsByCode(String code);

    /** Whether another material has this name in any case ({@code uk_print_materials_name}). */
    boolean nameTaken(String name, UUID excludingId);
}
