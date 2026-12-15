package com.stockflow.product.internal.repository;

import com.stockflow.product.internal.entity.PrintRuleChangeJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.UUID;

/**
 * The history of the print configuration; read newest first over {@code ix_print_rule_changes_at}, filtered by
 * {@link org.springframework.data.jpa.domain.Specification} (a method, a variant, a type, a tier, a layout) - optional
 * filters as nullable query parameters would need types PostgreSQL cannot infer for a NULL.
 */
public interface PrintRuleChangeJpaRepository extends JpaRepository<PrintRuleChangeJpaEntity, UUID>,
        JpaSpecificationExecutor<PrintRuleChangeJpaEntity> {
}
