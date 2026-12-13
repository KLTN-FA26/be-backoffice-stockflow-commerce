package com.stockflow.product.internal.repository;

import com.stockflow.product.internal.domain.PrintRuleChange;
import com.stockflow.product.internal.domain.PrintRuleChangeRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/** Implements the {@link PrintRuleChangeRepository} port: inserts only. */
@Repository
class PrintRuleChangeRepositoryAdapter implements PrintRuleChangeRepository {

    private final PrintRuleChangeJpaRepository jpa;

    PrintRuleChangeRepositoryAdapter(PrintRuleChangeJpaRepository jpa) {
        this.jpa = jpa;
    }

    @Override
    public void appendAll(List<PrintRuleChange> changes) {
        if (!changes.isEmpty()) {
            jpa.saveAll(PrintRulesPersistenceMapper.newEntities(changes));
        }
    }
}
