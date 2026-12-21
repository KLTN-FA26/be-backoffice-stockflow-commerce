package com.stockflow.product.internal.repository;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.product.internal.domain.PrintMaterial;
import com.stockflow.product.internal.domain.PrintMaterialRepository;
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
    public Optional<PrintMaterial> findByCode(String code) {
        return code == null ? Optional.empty() : jpa.findByCode(code).map(PrintMaterialRepositoryAdapter::toDomain);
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
    public boolean existsByCode(String code) {
        return jpa.existsByCode(code);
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
            if (ConstraintViolations.isViolationOf(ex, "uk_print_materials_code")) {
                throw new BusinessException(ErrorCode.PRINT_MATERIAL_CODE_TAKEN,
                        "Another print material has the code " + material.code());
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
