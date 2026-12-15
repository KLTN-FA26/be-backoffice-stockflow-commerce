package com.stockflow.product.internal.repository;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.product.internal.domain.PrintProductType;
import com.stockflow.product.internal.domain.PrintProductTypeRepository;
import com.stockflow.product.internal.domain.PrintShape;
import com.stockflow.product.internal.entity.PrintProductTypeJpaEntity;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Implements the {@link PrintProductTypeRepository} port; the materials are saved with their type. */
@Repository
class PrintProductTypeRepositoryAdapter implements PrintProductTypeRepository {

    private static final UUID NOBODY = new UUID(0L, 0L);

    private final PrintProductTypeJpaRepository jpa;

    PrintProductTypeRepositoryAdapter(PrintProductTypeJpaRepository jpa) {
        this.jpa = jpa;
    }

    @Override
    public Optional<PrintProductType> findById(UUID id) {
        return jpa.findById(id).map(PrintRulesPersistenceMapper::toDomain);
    }

    @Override
    public Optional<PrintProductType> findForUpdate(UUID id) {
        return jpa.lockById(id).map(PrintRulesPersistenceMapper::toDomain);
    }

    @Override
    public List<PrintProductType> findAll() {
        return jpa.findAllInOrder().stream().map(PrintRulesPersistenceMapper::toDomain).toList();
    }

    @Override
    public boolean existsById(UUID id) {
        return jpa.existsById(id);
    }

    @Override
    public boolean existsByCode(String code) {
        return jpa.existsByCode(code);
    }

    @Override
    public boolean nameTaken(String name, UUID excludingId) {
        return jpa.nameTaken(name, excludingId == null ? NOBODY : excludingId);
    }

    @Override
    public Optional<String> activeTypeTaking(PrintShape shape, String material, UUID excludingId) {
        return jpa.activeTypeTaking(shape.name(), material, excludingId == null ? NOBODY : excludingId);
    }

    /**
     * The type's UPDATE is flushed before its material rows (Hibernate's order), so a re-activation whose material an
     * ACTIVE type already takes is refused on the type's row by the cascade into the partial unique index.
     */
    @Override
    public PrintProductType save(PrintProductType type) {
        PrintProductTypeJpaEntity row = jpa.findById(type.id()).orElse(null);
        try {
            if (row != null) {
                PrintRulesPersistenceMapper.apply(type, row);
            } else {
                row = jpa.save(PrintRulesPersistenceMapper.newEntity(type));
            }
            jpa.flush();
        } catch (DataIntegrityViolationException ex) {
            // The service checked each of these; another request won the race to the key meanwhile.
            if (ConstraintViolations.isViolationOf(ex, "uk_print_product_types_code")) {
                throw new BusinessException(ErrorCode.PRINT_PRODUCT_TYPE_CODE_TAKEN,
                        "Another print product type has the code " + type.code());
            }
            if (ConstraintViolations.isViolationOf(ex, "uk_print_product_types_name")) {
                throw new BusinessException(ErrorCode.PRINT_PRODUCT_TYPE_NAME_TAKEN,
                        "Another print product type is named " + type.name());
            }
            if (ConstraintViolations.isViolationOf(ex, "uk_print_product_type_materials_active")) {
                throw new BusinessException(ErrorCode.PRINT_PRODUCT_TYPE_MATERIAL_TAKEN,
                        "An active print product type already takes one of the materials of " + type.code());
            }
            throw ex;
        }
        return PrintRulesPersistenceMapper.toDomain(row);
    }
}
