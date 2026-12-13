package com.stockflow.product.internal.repository;

import com.stockflow.product.internal.domain.PrintVariantRule;
import com.stockflow.product.internal.domain.PrintVariantRuleRepository;
import com.stockflow.product.internal.entity.PrintVariantRuleJpaEntity;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Implements the {@link PrintVariantRuleRepository} port. */
@Repository
class PrintVariantRuleRepositoryAdapter implements PrintVariantRuleRepository {

    private final PrintVariantRuleJpaRepository jpa;

    PrintVariantRuleRepositoryAdapter(PrintVariantRuleJpaRepository jpa) {
        this.jpa = jpa;
    }

    @Override
    public Optional<PrintVariantRule> findById(UUID id) {
        return jpa.findById(id).map(PrintRulesPersistenceMapper::toDomain);
    }

    @Override
    public List<PrintVariantRule> findByVariant(UUID variantId) {
        return jpa.findByVariantIdOrderByPrintMethodIdAscLayoutAsc(variantId).stream()
                .map(PrintRulesPersistenceMapper::toDomain).toList();
    }

    @Override
    public boolean existsById(UUID id) {
        return jpa.existsById(id);
    }

    @Override
    public PrintVariantRule save(PrintVariantRule rule) {
        PrintVariantRuleJpaEntity row = jpa.findById(rule.id()).orElse(null);
        if (row != null) {
            PrintRulesPersistenceMapper.apply(rule, row);
        } else {
            row = jpa.save(PrintRulesPersistenceMapper.newEntity(rule));
        }
        jpa.flush();
        return PrintRulesPersistenceMapper.toDomain(row);
    }

    @Override
    public void delete(PrintVariantRule rule) {
        jpa.findById(rule.id()).ifPresent(jpa::delete);
        jpa.flush();
    }
}
