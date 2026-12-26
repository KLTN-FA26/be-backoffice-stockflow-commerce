package com.stockflow.product.internal.domain;

import com.stockflow.common.domain.AggregateRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Persistence port for {@link PrintMaterial}. */
public interface PrintMaterialRepository extends AggregateRepository<PrintMaterial, UUID> {

    /** Every material, ACTIVE and INACTIVE, in display order ({@code sort_order}, then code). */
    List<PrintMaterial> findAll();

    /** The material a model of {@code shape} names {@code code}: a code is unique per shape, not overall. */
    Optional<PrintMaterial> findByShapeAndCode(PrintShape shape, String code);

    /** The materials of any shape with this code, in display order. */
    List<PrintMaterial> findByCode(String code);

    /** The material, its row locked ({@code FOR UPDATE}) until the transaction ends. */
    Optional<PrintMaterial> findForUpdate(UUID id);

    /** Whether {@code shape} has a material with this code ({@code uk_print_materials_code_shape}). */
    boolean existsByShapeAndCode(PrintShape shape, String code);

    /** Whether another material has this name in any case ({@code uk_print_materials_name}). */
    boolean nameTaken(String name, UUID excludingId);
}
