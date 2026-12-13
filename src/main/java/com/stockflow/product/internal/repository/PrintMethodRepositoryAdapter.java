package com.stockflow.product.internal.repository;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.product.internal.domain.PrintMethod;
import com.stockflow.product.internal.domain.PrintMethodRepository;
import com.stockflow.product.internal.entity.PrintMethodJpaEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Implements the {@link PrintMethodRepository} port. A method is loaded with its cells in one fetch-join statement and
 * saved with them; a unique key the service checked but another request won meanwhile surfaces at the flush, and is
 * answered with its own code rather than as a raw constraint violation.
 */
@Repository
class PrintMethodRepositoryAdapter implements PrintMethodRepository {

    /** No row has it: "exclude nobody" without a nullable parameter PostgreSQL cannot type. */
    private static final UUID NOBODY = new UUID(0L, 0L);

    private final PrintMethodJpaRepository jpa;
    private final EntityManager entityManager;

    PrintMethodRepositoryAdapter(PrintMethodJpaRepository jpa, EntityManager entityManager) {
        this.jpa = jpa;
        this.entityManager = entityManager;
    }

    @Override
    public Optional<PrintMethod> findById(UUID id) {
        return jpa.findWithCellsById(id).map(PrintRulesPersistenceMapper::toDomain);
    }

    @Override
    public Optional<PrintMethod> findByCode(String code) {
        return jpa.findWithCellsByCode(code).map(PrintRulesPersistenceMapper::toDomain);
    }

    @Override
    public Optional<PrintMethod> findForUpdate(UUID id) {
        return jpa.lockById(id).flatMap(locked -> jpa.findWithCellsById(id))
                .map(PrintRulesPersistenceMapper::toDomain);
    }

    @Override
    public List<PrintMethod> findAll() {
        return jpa.findAllWithCells().stream().map(PrintRulesPersistenceMapper::toDomain).toList();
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

    /**
     * Merges onto the managed row (cells initialised by the fetch join) or persists a new tree, then flushes. An
     * existing row's version is forced up: the cells are the inverse side of their association, so changing only them
     * would leave it where it was.
     */
    @Override
    public PrintMethod save(PrintMethod method) {
        PrintMethodJpaEntity row = jpa.findWithCellsById(method.id()).orElse(null);
        try {
            if (row != null) {
                PrintRulesPersistenceMapper.merge(method, row);
                entityManager.lock(row, LockModeType.PESSIMISTIC_FORCE_INCREMENT);
            } else {
                row = jpa.save(PrintRulesPersistenceMapper.newEntity(method));
            }
            jpa.flush();
        } catch (DataIntegrityViolationException ex) {
            if (ConstraintViolations.isViolationOf(ex, "uk_print_methods_code")) {
                throw new BusinessException(ErrorCode.PRINT_METHOD_CODE_TAKEN,
                        "Another print method has the code " + method.code());
            }
            if (ConstraintViolations.isViolationOf(ex, "uk_print_methods_name")) {
                throw new BusinessException(ErrorCode.PRINT_METHOD_NAME_TAKEN,
                        "Another print method is named " + method.spec().name());
            }
            throw ex;
        }
        return PrintRulesPersistenceMapper.toDomain(row);
    }
}
