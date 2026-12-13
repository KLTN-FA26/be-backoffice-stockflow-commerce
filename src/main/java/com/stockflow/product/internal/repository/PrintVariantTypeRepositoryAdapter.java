package com.stockflow.product.internal.repository;

import com.stockflow.product.internal.domain.PrintVariantType;
import com.stockflow.product.internal.domain.PrintVariantTypeRepository;
import com.stockflow.product.internal.entity.PrintVariantTypeJpaEntity;
import org.springframework.stereotype.Repository;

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
    public boolean existsById(UUID id) {
        return jpa.existsById(id);
    }

    @Override
    public PrintVariantType save(PrintVariantType choice) {
        PrintVariantTypeJpaEntity row = jpa.findById(choice.id()).orElse(null);
        if (row != null) {
            row.apply(choice.printProductTypeId());
        } else {
            row = jpa.save(PrintRulesPersistenceMapper.newEntity(choice));
        }
        jpa.flush();
        return PrintRulesPersistenceMapper.toDomain(row);
    }

    @Override
    public void delete(PrintVariantType choice) {
        jpa.findById(choice.id()).ifPresent(jpa::delete);
        jpa.flush();
    }
}
