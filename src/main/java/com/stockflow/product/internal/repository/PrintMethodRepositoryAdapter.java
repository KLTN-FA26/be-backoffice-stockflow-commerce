package com.stockflow.product.internal.repository;

import com.stockflow.product.internal.domain.PrintMethod;
import com.stockflow.product.internal.domain.PrintMethodRepository;
import com.stockflow.product.internal.entity.PrintMethodJpaEntity;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Implements the {@link PrintMethodRepository} port. A method is loaded with its cells in one fetch-join statement and
 * saved with them; a constraint the services did not see coming (two names racing past the check) surfaces at the
 * flush, as the database's refusal.
 */
@Repository
class PrintMethodRepositoryAdapter implements PrintMethodRepository {

    /** No row has it: "exclude nobody" without a nullable parameter PostgreSQL cannot type. */
    private static final UUID NOBODY = new UUID(0L, 0L);

    private final PrintMethodJpaRepository jpa;

    PrintMethodRepositoryAdapter(PrintMethodJpaRepository jpa) {
        this.jpa = jpa;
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

    /** Merges onto the managed row (cells initialised by the fetch join) or persists a new tree, then flushes. */
    @Override
    public PrintMethod save(PrintMethod method) {
        PrintMethodJpaEntity row = jpa.findWithCellsById(method.id()).orElse(null);
        if (row != null) {
            PrintRulesPersistenceMapper.merge(method, row);
        } else {
            row = jpa.save(PrintRulesPersistenceMapper.newEntity(method));
        }
        jpa.flush();
        return PrintRulesPersistenceMapper.toDomain(row);
    }
}
