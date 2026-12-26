package com.stockflow.product.internal.repository;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.product.internal.domain.PrintMaterial;
import com.stockflow.product.internal.domain.PrintMaterialRepository;
import com.stockflow.product.internal.domain.PrintShape;
import com.stockflow.product.internal.entity.PrintMaterialJpaEntity;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Implements the {@link PrintMaterialRepository} port. */
@Repository
class PrintMaterialRepositoryAdapter implements PrintMaterialRepository {

    private static final UUID NOBODY = new UUID(0L, 0L);

    private final PrintMaterialJpaRepository jpa;

    PrintMaterialRepositoryAdapter(PrintMaterialJpaRepository jpa) {
        this.jpa = jpa;
    }

    @Override
    public Optional<PrintMaterial> findById(UUID id) {
        return jpa.findById(id).map(PrintMaterialRepositoryAdapter::toDomain);
    }

    @Override
    public List<PrintMaterial> findAll() {
        return jpa.findAllInOrder().stream().map(PrintMaterialRepositoryAdapter::toDomain).toList();
    }

    @Override
    public Optional<PrintMaterial> findByShapeAndCode(PrintShape shape, String code) {
        // A template written before templates had a model has neither.
        return shape == null || code == null ? Optional.empty()
                : jpa.findByShapeAndCode(shape, code).map(PrintMaterialRepositoryAdapter::toDomain);
    }

    @Override
    public List<PrintMaterial> findByCode(String code) {
        return code == null ? List.of()
                : jpa.findByCodeInOrder(code).stream().map(PrintMaterialRepositoryAdapter::toDomain).toList();
    }

    @Override
    public Optional<PrintMaterial> findForUpdate(UUID id) {
        return jpa.lockById(id).map(PrintMaterialRepositoryAdapter::toDomain);
    }

    @Override
    public boolean existsById(UUID id) {
        return jpa.existsById(id);
    }

    @Override
    public boolean existsByShapeAndCode(PrintShape shape, String code) {
        return jpa.existsByShapeAndCode(shape, code);
    }

    @Override
    public boolean nameTaken(String name, UUID excludingId) {
        return jpa.nameTaken(name, excludingId == null ? NOBODY : excludingId);
    }

    @Override
    public PrintMaterial save(PrintMaterial material) {
        PrintMaterialJpaEntity row = jpa.findById(material.id()).orElse(null);
        try {
            if (row == null) {
                row = new PrintMaterialJpaEntity(material.id(), material.code(), material.shape());
                apply(material, row);
                row = jpa.save(row);
            } else {
                apply(material, row);
            }
            jpa.flush();
        } catch (DataIntegrityViolationException ex) {
            // The service checked each of these; another request won the race to the key meanwhile.
            if (ConstraintViolations.isViolationOf(ex, "uk_print_materials_code_shape")) {
                throw new BusinessException(ErrorCode.PRINT_MATERIAL_CODE_TAKEN,
                        "Another %s print material has the code %s".formatted(material.shape(), material.code()));
            }
            if (ConstraintViolations.isViolationOf(ex, "uk_print_materials_name")) {
                throw new BusinessException(ErrorCode.PRINT_MATERIAL_NAME_TAKEN,
                        "Another print material is named " + material.name());
            }
            throw ex;
        }
        return toDomain(row);
    }

    private static void apply(PrintMaterial material, PrintMaterialJpaEntity row) {
        row.apply(material.name(), material.tone(), material.customerNote(), material.status(), material.sortOrder());
    }

    static PrintMaterial toDomain(PrintMaterialJpaEntity row) {
        return new PrintMaterial(row.getId(), row.getCode(), row.getShape(), row.getName(), row.getTone(),
                row.getCustomerNote(), row.getSortOrder(), row.getStatus(), row.getVersion());
    }
}
