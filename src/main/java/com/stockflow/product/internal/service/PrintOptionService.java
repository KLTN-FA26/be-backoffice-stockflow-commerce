package com.stockflow.product.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import com.stockflow.product.api.PrintOption;
import com.stockflow.product.internal.domain.PrintMethod;
import com.stockflow.product.internal.domain.PrintMethodRepository;
import com.stockflow.product.internal.domain.PrintProductTypeRepository;
import com.stockflow.product.internal.domain.PrintRuleResolver;
import com.stockflow.product.internal.domain.PrintVariantRule;
import com.stockflow.product.internal.domain.PrintVariantRuleRepository;
import com.stockflow.product.internal.domain.PrintVariantType;
import com.stockflow.product.internal.domain.PrintVariantTypeRepository;
import com.stockflow.product.internal.domain.TemplatePrintFacts;
import com.stockflow.product.internal.entity.CustomizationTemplateJpaEntity;
import com.stockflow.product.internal.entity.VariantJpaEntity;
import com.stockflow.product.internal.repository.CustomizationTemplateJpaRepository;
import com.stockflow.product.internal.repository.VariantJpaRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The effective print rules, read: {@link PrintMethods} for the other modules, and the admin's "look a variant up"
 * (plan §3.5). The rule itself is {@link PrintRuleResolver}'s; this class loads what it needs in a fixed number of
 * statements whatever the number of templates - the templates, the variants' manual types, the variants' exceptions,
 * every method with its cells, every type with its materials - and asks it.
 *
 * <p>Not cached: the template reads next to it ({@code PrintConfigs}) are not either, and the configuration is a few
 * dozen rows read in five statements.</p>
 */
@Service
public class PrintOptionService implements PrintMethods {

    private final CustomizationTemplateJpaRepository templates;
    private final VariantJpaRepository variants;
    private final PrintMethodRepository methods;
    private final PrintProductTypeRepository types;
    private final PrintVariantRuleRepository exceptions;
    private final PrintVariantTypeRepository manualTypes;

    PrintOptionService(CustomizationTemplateJpaRepository templates, VariantJpaRepository variants,
                       PrintMethodRepository methods, PrintProductTypeRepository types,
                       PrintVariantRuleRepository exceptions, PrintVariantTypeRepository manualTypes) {
        this.templates = templates;
        this.variants = variants;
        this.methods = methods;
        this.types = types;
        this.exceptions = exceptions;
        this.manualTypes = manualTypes;
    }

    /** A template with its effective rule, as the admin looks it up. */
    public record TemplateRule(UUID templateId, String code, String name, boolean active, UUID variantId,
                               PrintRuleResolver.Resolution resolution) {
    }

    /** A variant as the print screens name it. */
    public record VariantInfo(UUID id, String sku, String name, UUID productId) {

        static VariantInfo of(VariantJpaEntity v) {
            return new VariantInfo(v.getId(), v.getSku(), v.getName(), v.getProductId());
        }
    }

    /** The effective rules of every template of one variant (plan §3.5 "look a variant up"). */
    public record VariantRules(VariantInfo variant, List<TemplateRule> templates) {
    }

    @Override
    @Transactional(readOnly = true)
    public List<PrintOption> optionsOf(UUID templateId) {
        return optionsOf(List.of(templateId)).get(templateId);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, List<PrintOption>> optionsOf(Collection<UUID> templateIds) {
        Map<UUID, List<PrintOption>> result = new LinkedHashMap<>();
        Set<UUID> asked = new LinkedHashSet<>(templateIds);
        asked.forEach(id -> result.put(id, List.of()));
        if (asked.isEmpty()) {
            return result;
        }
        for (TemplateRule rule : resolve(templates.findAllById(asked))) {
            result.put(rule.templateId(), rule.resolution().options());
        }
        return result;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PrintOption> option(UUID templateId, String methodCode, String printLayout) {
        if (methodCode == null || printLayout == null) {
            return Optional.empty();
        }
        return optionsOf(templateId).stream().filter(o -> o.isOf(methodCode, printLayout)).findFirst();
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PrintMethodSummary> methodByCode(String code) {
        if (code == null) {
            return Optional.empty();
        }
        return methods.findByCode(code).map(PrintOptionService::summary);
    }

    @Override
    @Transactional(readOnly = true)
    public List<PrintMethodSummary> all() {
        return methods.findAll().stream().map(PrintOptionService::summary)
                .sorted(java.util.Comparator.comparingInt(PrintMethodSummary::sortOrder)
                        .thenComparing(PrintMethodSummary::code)).toList();
    }

    /** Every method is read and filtered: the configuration is a few dozen rows, one statement whatever is asked. */
    @Override
    @Transactional(readOnly = true)
    public Map<UUID, PrintMethodSummary> methodsById(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        Set<UUID> asked = new HashSet<>(ids);
        Map<UUID, PrintMethodSummary> found = new LinkedHashMap<>();
        methods.findAll().stream().filter(m -> asked.contains(m.id())).forEach(m -> found.put(m.id(), summary(m)));
        return found;
    }

    private static PrintMethodSummary summary(PrintMethod m) {
        return new PrintMethodSummary(m.id(), m.code(), m.spec().name(), m.status().name(), m.spec().customerNote(),
                m.spec().sortOrder(), m.spec().minOrderQuantity(), m.spec().leadTimeDays(),
                m.spec().plateLife().reuse().name(), m.spec().plateLife().idleMonths(),
                m.spec().plateLife().lifeUnits());
    }

    /**
     * Every template of a variant with its effective rule, sources and incomplete cells, by template code.
     *
     * @throws BusinessException {@code VARIANT_NOT_FOUND}
     */
    @Transactional(readOnly = true)
    public VariantRules ofVariant(UUID variantId, String sku) {
        VariantJpaEntity variant = (variantId != null ? variants.findById(variantId) : variants.findBySku(sku))
                .orElseThrow(() -> new BusinessException(ErrorCode.VARIANT_NOT_FOUND));
        return new VariantRules(VariantInfo.of(variant),
                resolve(templates.findByVariantIdOrderByCodeAsc(variant.getId())));
    }

    /** Every template, any status, with its effective rule: the type tab's assignments and unmatched templates. */
    @Transactional(readOnly = true)
    public List<TemplateRule> everyTemplate() {
        return resolve(templates.findAll());
    }

    /**
     * How many variants offer each method through their active template (plan §3.5 "from a method, the number of
     * variants"), by method id.
     */
    @Transactional(readOnly = true)
    public Map<UUID, Long> variantsOffering() {
        Map<UUID, Set<UUID>> variantsByMethod = new HashMap<>();
        for (TemplateRule rule : resolve(templates.findByActiveTrue())) {
            for (PrintOption option : rule.resolution().options()) {
                variantsByMethod.computeIfAbsent(option.printMethodId(), id -> new java.util.HashSet<>())
                        .add(rule.variantId());
            }
        }
        return variantsByMethod.entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, e -> (long) e.getValue().size()));
    }

    /**
     * Every active template with its effective rule under {@code every} - the methods as given rather than as stored:
     * the admin's impact preview resolves the configuration with a method edited in memory and never saved.
     */
    @Transactional(readOnly = true)
    public List<TemplateRule> activeTemplatesUnder(List<PrintMethod> every) {
        return resolve(templates.findByActiveTrue(), every);
    }

    /** {@code found} with their effective rules, in their order: five statements, whatever their number. */
    List<TemplateRule> resolve(List<CustomizationTemplateJpaEntity> found) {
        return found.isEmpty() ? List.of() : resolve(found, methods.findAll());
    }

    private List<TemplateRule> resolve(List<CustomizationTemplateJpaEntity> found, List<PrintMethod> every) {
        if (found.isEmpty()) {
            return List.of();
        }
        Set<UUID> variantIds = found.stream().map(CustomizationTemplateJpaEntity::getVariantId)
                .collect(Collectors.toSet());
        Map<UUID, UUID> manual = manualTypes.findByVariants(variantIds).stream()
                .collect(Collectors.toMap(PrintVariantType::variantId, PrintVariantType::printProductTypeId));
        Map<UUID, List<PrintVariantRule>> exceptionsByVariant = exceptions.findByVariants(variantIds).stream()
                .collect(Collectors.groupingBy(PrintVariantRule::variantId));
        PrintRuleResolver resolver = new PrintRuleResolver(every, types.findAll());
        return found.stream()
                .map(t -> new TemplateRule(t.getId(), t.getCode(), t.getName(), t.isActive(), t.getVariantId(),
                        resolver.resolve(TemplatePrintFacts.of(t.getId(), t.getVariantId(), t.getModelParams()),
                        manual.get(t.getVariantId()),
                        exceptionsByVariant.getOrDefault(t.getVariantId(), List.of()))))
                .toList();
    }

    /** The variants of {@code ids} by id, in one statement. */
    @Transactional(readOnly = true)
    public Map<UUID, VariantInfo> variantsById(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        return variants.findAllById(Set.copyOf(ids)).stream().map(VariantInfo::of)
                .collect(Collectors.toMap(VariantInfo::id, Function.identity()));
    }
}
