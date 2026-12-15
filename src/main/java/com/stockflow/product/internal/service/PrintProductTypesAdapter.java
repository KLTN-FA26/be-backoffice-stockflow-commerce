package com.stockflow.product.internal.service;

import com.stockflow.product.api.PrintProductTypeSummary;
import com.stockflow.product.api.PrintProductTypes;
import com.stockflow.product.internal.domain.PrintProductType;
import com.stockflow.product.internal.domain.PrintProductTypeRepository;
import com.stockflow.product.internal.domain.PrintVariantType;
import com.stockflow.product.internal.domain.PrintVariantTypeRepository;
import com.stockflow.product.internal.domain.TemplatePrintFacts;
import com.stockflow.product.internal.domain.VariantPrintTypes;
import com.stockflow.product.internal.entity.CustomizationTemplateJpaEntity;
import com.stockflow.product.internal.repository.CustomizationTemplateJpaRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * {@link PrintProductTypes} for the other modules (ADR-0021): the type of each variant by {@link VariantPrintTypes}, the
 * rule of the print options, from three statements whatever the number of variants - the variants' active templates
 * (one per variant, {@code uk_customization_templates_active}), their manual types, every type with its materials.
 */
@Service
public class PrintProductTypesAdapter implements PrintProductTypes {

    private final PrintProductTypeRepository types;
    private final PrintVariantTypeRepository manualTypes;
    private final CustomizationTemplateJpaRepository templates;

    PrintProductTypesAdapter(PrintProductTypeRepository types, PrintVariantTypeRepository manualTypes,
                             CustomizationTemplateJpaRepository templates) {
        this.types = types;
        this.manualTypes = manualTypes;
        this.templates = templates;
    }

    @Override
    @Transactional(readOnly = true)
    public List<PrintProductTypeSummary> all() {
        return types.findAll().stream().map(PrintProductTypesAdapter::summary).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PrintProductTypeSummary> find(UUID id) {
        return id == null ? Optional.empty() : types.findAll().stream().filter(t -> t.id().equals(id)).findFirst()
                .map(PrintProductTypesAdapter::summary);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, PrintProductTypeSummary> ofVariants(Collection<UUID> variantIds) {
        if (variantIds == null || variantIds.isEmpty()) {
            return Map.of();
        }
        Set<UUID> asked = new HashSet<>(variantIds);
        asked.remove(null);
        if (asked.isEmpty()) {
            return Map.of();
        }
        Map<UUID, CustomizationTemplateJpaEntity> activeTemplates = templates.findByVariantIdInAndActiveTrue(asked)
                .stream().collect(Collectors.toMap(CustomizationTemplateJpaEntity::getVariantId, Function.identity(),
                        (a, b) -> a));
        Map<UUID, UUID> manual = manualTypes.findByVariants(asked).stream()
                .collect(Collectors.toMap(PrintVariantType::variantId, PrintVariantType::printProductTypeId));
        VariantPrintTypes rule = new VariantPrintTypes(types.findAll());
        Map<UUID, PrintProductTypeSummary> found = new LinkedHashMap<>();
        for (UUID variant : asked) {
            CustomizationTemplateJpaEntity template = activeTemplates.get(variant);
            TemplatePrintFacts facts = template == null ? null
                    : TemplatePrintFacts.of(template.getId(), variant, template.getModelParams());
            rule.typeOf(facts, manual.get(variant)).ifPresent(type -> found.put(variant, summary(type)));
        }
        return found;
    }

    private static PrintProductTypeSummary summary(PrintProductType type) {
        return new PrintProductTypeSummary(type.id(), type.code(), type.name(), type.shape().name(), type.sortOrder(),
                type.status().name());
    }
}
