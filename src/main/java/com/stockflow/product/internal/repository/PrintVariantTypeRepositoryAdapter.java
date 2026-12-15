package com.stockflow.product.internal.repository;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.product.internal.domain.PrintRules;
import com.stockflow.product.internal.domain.PrintVariantType;
import com.stockflow.product.internal.domain.PrintVariantTypeRepository;
import com.stockflow.product.internal.entity.PrintVariantTypeJpaEntity;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Implements the {@link PrintVariantTypeRepository} port. The flush is where {@code tg_print_variant_types_shape}
 * answers, under the variant's lock, for a template written meanwhile.
 */
@Repository
class PrintVariantTypeRepositoryAdapter implements PrintVariantTypeRepository {

    private final PrintVariantTypeJpaRepository jpa;

    PrintVariantTypeRepositoryAdapter(PrintVariantTypeJpaRepository jpa) {
        this.jpa = jpa;
    }

    @Override
    public Optional<PrintVariantType> findById(UUID id) {
        return jpa.findById(id).map(PrintRulesPersistenceMapper::toDomain);
    }

    @Override
    public Optional<PrintVariantType> findByVariant(UUID variantId) {
        return jpa.findByVariantId(variantId).map(PrintRulesPersistenceMapper::toDomain);
    }

    @Override
    public List<PrintVariantType> findByVariants(Collection<UUID> variantIds) {
        if (variantIds.isEmpty()) {
            return List.of();
        }
        return jpa.findByVariantIdIn(variantIds).stream().map(PrintRulesPersistenceMapper::toDomain).toList();
    }

    @Override
    public List<PrintVariantType> findAll() {
        return jpa.findAll().stream().map(PrintRulesPersistenceMapper::toDomain).toList();
    }

    @Override
    public boolean existsById(UUID id) {
        return jpa.existsById(id);
    }

    @Override
    public PrintVariantType save(PrintVariantType choice) {
        PrintVariantTypeJpaEntity row = jpa.findById(choice.id()).orElse(null);
        try {
            if (row != null) {
                row.apply(choice.printProductTypeId());
            } else {
                row = jpa.save(PrintRulesPersistenceMapper.newEntity(choice));
            }
            jpa.flush();
        } catch (DataIntegrityViolationException ex) {
            if (ConstraintViolations.isViolationOf(ex, "uk_print_variant_types_variant")) {
                throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                        "The variant was put in a print product type by someone else meanwhile");
            }
            if (ConstraintViolations.isViolationOf(ex, "tg_print_variant_types_shape")) {
                throw PrintRules.invalid("printProductTypeId", "Shape",
                        "A template of this variant, written meanwhile, has a model of the other shape");
            }
            throw ex;
        }
        return PrintRulesPersistenceMapper.toDomain(row);
    }

    @Override
    public void delete(PrintVariantType choice) {
        jpa.findById(choice.id()).ifPresent(jpa::delete);
        jpa.flush();
    }
}
