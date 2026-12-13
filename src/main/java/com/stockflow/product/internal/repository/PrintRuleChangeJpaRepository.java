package com.stockflow.product.internal.repository;

import com.stockflow.product.internal.entity.PrintRuleChangeJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** The history of the print configuration; read newest first over {@code ix_print_rule_changes_at}. */
public interface PrintRuleChangeJpaRepository extends JpaRepository<PrintRuleChangeJpaEntity, UUID> {
}
