package com.stockflow.product.internal.repository;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.domain.PrintVariantRule;
import com.stockflow.product.internal.domain.PrintVariantRuleRepository;
import com.stockflow.product.internal.entity.PrintVariantRuleJpaEntity;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;

import java.util.Collection;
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
    public List<PrintVariantRule> findByVariants(Collection<UUID> variantIds) {
        if (variantIds.isEmpty()) {
            return List.of();
        }
        return jpa.findByVariantIdIn(variantIds).stream().map(PrintRulesPersistenceMapper::toDomain).toList();
    }

    @Override
    public List<PrintVariantRule> findByMethod(UUID printMethodId) {
        return jpa.findByPrintMethodIdOrderByVariantIdAscLayoutAsc(printMethodId).stream()
                .map(PrintRulesPersistenceMapper::toDomain).toList();
    }

    @Override
    public List<PrintVariantRule> findAll() {
        return jpa.findAll().stream().map(PrintRulesPersistenceMapper::toDomain).toList();
    }

    @Override
    public Optional<PrintVariantRule> findCell(UUID variantId, UUID printMethodId, PrintLayout layout) {
        return jpa.findByVariantIdAndPrintMethodIdAndLayout(variantId, printMethodId, layout)
                .map(PrintRulesPersistenceMapper::toDomain);
    }

    @Override
    public boolean existsById(UUID id) {
        return jpa.existsById(id);
    }

    /**
     * @throws BusinessException {@code OPTIMISTIC_LOCK} when another request wrote the exception of the same cell
     *         meanwhile ({@code uk_print_variant_rules_cell}): this one was based on a read without it
     */
    @Override
    public PrintVariantRule save(PrintVariantRule rule) {
        PrintVariantRuleJpaEntity row = jpa.findById(rule.id()).orElse(null);
        try {
            if (row != null) {
                PrintRulesPersistenceMapper.apply(rule, row);
            } else {
                row = jpa.save(PrintRulesPersistenceMapper.newEntity(rule));
            }
            jpa.flush();
        } catch (DataIntegrityViolationException ex) {
            if (ConstraintViolations.isViolationOf(ex, "uk_print_variant_rules_cell")) {
                throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                        "Another exception for this variant, method and layout was saved meanwhile");
            }
            throw ex;
        }
        return PrintRulesPersistenceMapper.toDomain(row);
    }

    @Override
    public void delete(PrintVariantRule rule) {
        jpa.findById(rule.id()).ifPresent(jpa::delete);
        jpa.flush();
    }
}
