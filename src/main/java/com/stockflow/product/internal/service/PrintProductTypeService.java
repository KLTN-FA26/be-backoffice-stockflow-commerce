package com.stockflow.product.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.product.internal.domain.PrintConfigStatus;
import com.stockflow.product.internal.domain.PrintProductType;
import com.stockflow.product.internal.domain.PrintProductTypeRepository;
import com.stockflow.product.internal.domain.PrintRuleResolver;
import com.stockflow.product.internal.domain.PrintRuleRows;
import com.stockflow.product.internal.domain.PrintRules;
import com.stockflow.product.internal.domain.PrintShape;
import com.stockflow.product.internal.domain.PrintVariantType;
import com.stockflow.product.internal.domain.PrintVariantTypeRepository;
import com.stockflow.product.internal.entity.CustomizationTemplateJpaEntity;
import com.stockflow.product.internal.repository.CustomizationTemplateJpaRepository;
import com.stockflow.product.internal.repository.VariantJpaRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Print product types and which variants belong to them (design-3d-print plan §3.2, §10 V3, V14): the admin's type
 * tab, the automatic match by the model's shape and material, and a variant put in a type by hand. A type's code and
 * shape never change, and a type is never deleted - switched off, it gives no option, even to a variant put in it by
 * hand, and takes part in no automatic match.
 *
 * <p>One ACTIVE type per (shape, material) keeps the automatic match unambiguous: checked here before every save that
 * could break it (a create, a change of materials, a re-activation), so the editor is told which material and which
 * type; {@code uk_print_product_type_materials_active} is the net under a race. Every write appends its history rows
 * ({@link PrintRuleHistory}).</p>
 */
@Service
public class PrintProductTypeService {

    private final PrintProductTypeRepository types;
    private final PrintVariantTypeRepository manualTypes;
    private final CustomizationTemplateJpaRepository templates;
    private final VariantJpaRepository variants;
    private final PrintOptionService options;
    private final PrintRuleHistory history;
    private final PrintMaterialService printMaterials;

    PrintProductTypeService(PrintProductTypeRepository types, PrintVariantTypeRepository manualTypes,
                            CustomizationTemplateJpaRepository templates, VariantJpaRepository variants,
                            PrintOptionService options, PrintRuleHistory history,
                            PrintMaterialService printMaterials) {
        this.types = types;
        this.manualTypes = manualTypes;
        this.templates = templates;
        this.variants = variants;
        this.options = options;
        this.history = history;
        this.printMaterials = printMaterials;
    }

    /** A type and how many variants belong to it now (manually or by the automatic match). */
    public record View(PrintProductType type, long variantCount) {
    }

    /** A template of a variant as the type tab lists it. */
    public record TemplateRef(UUID templateId, String code, String name, boolean active) {
    }

    /**
     * A variant that belongs to a type.
     *
     * @param source    {@code MANUAL} or {@code AUTOMATIC}
     * @param templates the variant's templates that resolve to the type (none for a variant put in it by hand that has
     *                  no template yet)
     */
    public record Member(PrintOptionService.VariantInfo variant, PrintRuleResolver.TypeSource source,
                         List<TemplateRef> templates) {
    }

    /**
     * A template that belongs to no ACTIVE type, so it offers nothing but what an exception switches on (V14).
     *
     * @param manualType the variant's manual type when it is the reason (INACTIVE), else null
     */
    public record Unmatched(TemplateRef template, PrintOptionService.VariantInfo variant, PrintShape shape,
                            String material, PrintRuleResolver.TypeProblem problem, PrintProductType manualType,
                            int optionCount) {
    }

    /** A variant's manual type. */
    public record VariantTypeView(PrintOptionService.VariantInfo variant, PrintVariantType choice,
                                  PrintProductType type) {
    }

    @Transactional(readOnly = true)
    public List<View> list(PrintConfigStatus status) {
        Map<UUID, Set<UUID>> members = memberVariants();
        return types.findAll().stream()
                .filter(t -> status == null || t.status() == status)
                .map(t -> new View(t, members.getOrDefault(t.id(), Set.of()).size()))
                .toList();
    }

    @Transactional(readOnly = true)
    public View get(UUID id) {
        PrintProductType type = found(id);
        return new View(type, memberVariants().getOrDefault(id, Set.of()).size());
    }

    /**
     * A new, ACTIVE type.
     *
     * @throws BusinessException {@code PRINT_RULE_INVALID}; {@code PRINT_PRODUCT_TYPE_CODE_TAKEN},
     *         {@code PRINT_PRODUCT_TYPE_NAME_TAKEN}, {@code PRINT_PRODUCT_TYPE_MATERIAL_TAKEN}
     */
    @Transactional
    @Auditable(action = AuditAction.CREATE, resourceType = "product-print-product-type",
            resourceId = "#result?.type().id()")
    public View create(String code, PrintShape shape, String name, Integer sortOrder, Collection<String> materials,
                       String note, UUID actor) {
        PrintRuleHistory.ChangeSet changes = history.open(actor, note);
        if (shape == null) {
            throw PrintRules.invalid("shape", "NotNull", "Choose the shape: CUP, BAG or BOX");
        }
        PrintProductType type = PrintProductType.create(Identifiers.newId(), code, shape, name,
                Objects.requireNonNullElse(sortOrder, 0), materials == null ? List.of() : materials);
        if (types.existsByCode(type.code())) {
            throw new BusinessException(ErrorCode.PRINT_PRODUCT_TYPE_CODE_TAKEN,
                    "Another print product type has the code " + type.code());
        }
        requireNameFree(type.name(), null);
        requireMaterialsKnown(type, Set.of());
        requireMaterialsFree(type);
        PrintProductType saved = types.save(type);
        changes.created(PrintRuleHistory.Subject.productType(saved.id()), PrintRuleRows.of(saved));
        changes.append();
        return new View(saved, 0);
    }

    /**
     * Name, sort order and materials; each left out (null) keeps the stored value. Code and shape never change.
     *
     * @throws BusinessException {@code PRINT_PRODUCT_TYPE_NOT_FOUND}; {@code OPTIMISTIC_LOCK}; {@code PRINT_RULE_INVALID};
     *         {@code PRINT_PRODUCT_TYPE_NAME_TAKEN}; {@code PRINT_PRODUCT_TYPE_MATERIAL_TAKEN}
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "product-print-product-type", resourceId = "#id")
    public View update(UUID id, long version, String name, Integer sortOrder, Collection<String> materials,
                       String note, UUID actor) {
        PrintRuleHistory.ChangeSet changes = history.open(actor, note);
        PrintProductType type = locked(id);
        Map<String, Object> before = PrintRuleRows.of(type);
        Set<String> hadMaterials = type.materials();
        String oldName = type.name();
        String newName = Objects.requireNonNullElse(name, oldName);
        type.update(version, newName, Objects.requireNonNullElse(sortOrder, type.sortOrder()),
                materials == null ? type.materials() : materials);
        if (!newName.equalsIgnoreCase(oldName)) {
            requireNameFree(newName, id);
        }
        requireMaterialsKnown(type, hadMaterials);
        if (type.isActive()) {
            requireMaterialsFree(type);
        }
        changes.updated(PrintRuleHistory.Subject.productType(id), before, PrintRuleRows.of(type));
        PrintProductType saved = changes.isEmpty() ? type : types.save(type);
        changes.append();
        return new View(saved, memberVariants().getOrDefault(id, Set.of()).size());
    }

    /**
     * Back in the automatic match and for the variants put in it by hand.
     *
     * @throws BusinessException {@code PRINT_PRODUCT_TYPE_MATERIAL_TAKEN} when an ACTIVE type took one of its materials
     *         meanwhile
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "product-print-product-type", resourceId = "#id")
    public View activate(UUID id, long version, String note, UUID actor) {
        return switchTo(id, version, PrintConfigStatus.ACTIVE, note, actor);
    }

    /** No longer matched and no longer giving options, even to a variant put in it by hand (V3). */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "product-print-product-type", resourceId = "#id")
    public View deactivate(UUID id, long version, String note, UUID actor) {
        return switchTo(id, version, PrintConfigStatus.INACTIVE, note, actor);
    }

    private View switchTo(UUID id, long version, PrintConfigStatus target, String note, UUID actor) {
        PrintRuleHistory.ChangeSet changes = history.open(actor, note);
        PrintProductType type = locked(id);
        type.requireVersion(version);
        if (type.status() != target) {
            Map<String, Object> before = PrintRuleRows.of(type);
            if (target == PrintConfigStatus.ACTIVE) {
                type.activate(version);
                requireMaterialsFree(type);
            } else {
                type.deactivate(version);
            }
            changes.updated(PrintRuleHistory.Subject.productType(id), before, PrintRuleRows.of(type));
            type = types.save(type);
            changes.append();
        }
        return new View(type, memberVariants().getOrDefault(id, Set.of()).size());
    }

    /**
     * The variants that belong to a type now: put in it by hand (with or without a template yet), or matched by a
     * template's model. By SKU.
     */
    @Transactional(readOnly = true)
    public List<Member> members(UUID typeId) {
        found(typeId);
        Map<UUID, PrintRuleResolver.TypeSource> source = new LinkedHashMap<>();
        Map<UUID, List<TemplateRef>> refs = new LinkedHashMap<>();
        for (PrintOptionService.TemplateRule rule : options.everyTemplate()) {
            PrintRuleResolver.Resolution r = rule.resolution();
            if (r.type() != null && r.type().id().equals(typeId)) {
                source.put(rule.variantId(), r.typeSource());
                refs.computeIfAbsent(rule.variantId(), v -> new ArrayList<>()).add(ref(rule));
            }
        }
        for (PrintVariantType manual : manualTypes.findAll()) {
            if (manual.printProductTypeId().equals(typeId)) {
                source.putIfAbsent(manual.variantId(), PrintRuleResolver.TypeSource.MANUAL);
            }
        }
        Map<UUID, PrintOptionService.VariantInfo> named = options.variantsById(source.keySet());
        return source.entrySet().stream()
                .filter(e -> named.containsKey(e.getKey()))
                .map(e -> new Member(named.get(e.getKey()), e.getValue(), refs.getOrDefault(e.getKey(), List.of())))
                .sorted(Comparator.comparing(m -> m.variant().sku()))
                .toList();
    }

    /**
     * Every template with a model that belongs to no ACTIVE type (V14): it offers nothing but what an exception
     * switches on. A template with no model is listed too - it can offer nothing at all. By SKU, then template code.
     */
    @Transactional(readOnly = true)
    public List<Unmatched> unmatched() {
        List<PrintOptionService.TemplateRule> without = options.everyTemplate().stream()
                .filter(rule -> rule.resolution().type() == null)
                .toList();
        Map<UUID, PrintOptionService.VariantInfo> named = options.variantsById(without.stream()
                .map(PrintOptionService.TemplateRule::variantId).collect(Collectors.toSet()));
        return without.stream()
                .map(rule -> {
                    PrintRuleResolver.Resolution r = rule.resolution();
                    return new Unmatched(ref(rule), named.get(rule.variantId()), r.template().shape(),
                            r.template().material(), r.typeProblem(), r.manualType(), r.options().size());
                })
                .sorted(Comparator.comparing((Unmatched u) -> u.variant() == null ? "" : u.variant().sku())
                        .thenComparing(u -> u.template().code()))
                .toList();
    }

    /** The variant's manual type, if any. */
    @Transactional(readOnly = true)
    public Optional<VariantTypeView> variantType(UUID variantId) {
        PrintOptionService.VariantInfo variant = variant(variantId);
        return manualTypes.findByVariant(variantId)
                .map(choice -> new VariantTypeView(variant, choice, types.findById(choice.printProductTypeId())
                        .orElse(null)));
    }

    /**
     * Puts the variant in a type by hand, or moves it to another. The type must be ACTIVE and of the shape of every
     * template model of the variant.
     *
     * @param version the version of the manual choice the editor read; null when they read none (a first choice)
     * @throws BusinessException {@code VARIANT_NOT_FOUND}, {@code PRINT_PRODUCT_TYPE_NOT_FOUND};
     *         {@code PRINT_PRODUCT_TYPE_INACTIVE}; {@code PRINT_RULE_INVALID} (shape); {@code OPTIMISTIC_LOCK} when a
     *         choice exists and {@code version} is not its version
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "product-print-variant-type", resourceId = "#variantId")
    public VariantTypeView chooseType(UUID variantId, UUID typeId, Long version, String note, UUID actor) {
        PrintRuleHistory.ChangeSet changes = history.open(actor, note);
        PrintOptionService.VariantInfo variant = variant(variantId);
        PrintProductType type = found(typeId);
        if (!type.isActive()) {
            throw new BusinessException(ErrorCode.PRINT_PRODUCT_TYPE_INACTIVE,
                    "Print product type %s is inactive".formatted(type.code()));
        }
        List<PrintShape> shapes = modelShapes(variantId);
        Optional<PrintVariantType> existing = manualTypes.findByVariant(variantId);
        PrintVariantType saved;
        if (existing.isPresent()) {
            PrintVariantType choice = existing.get();
            if (version == null || version != choice.version()) {
                throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                        "Variant %s's print product type changed meanwhile".formatted(variant.sku()));
            }
            Map<String, Object> before = PrintRuleRows.of(choice);
            choice.moveTo(version, type, shapes);
            changes.updated(PrintRuleHistory.Subject.variantType(variantId), before, PrintRuleRows.of(choice));
            saved = changes.isEmpty() ? choice : manualTypes.save(choice);
        } else {
            if (version != null) {
                throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                        "Variant %s's print product type was removed meanwhile".formatted(variant.sku()));
            }
            saved = manualTypes.save(PrintVariantType.choose(Identifiers.newId(), variantId, type, shapes));
            changes.created(PrintRuleHistory.Subject.variantType(variantId), PrintRuleRows.of(saved));
        }
        changes.append();
        return new VariantTypeView(variant, saved, type);
    }

    /**
     * Back to the automatic match.
     *
     * @throws BusinessException {@code VARIANT_NOT_FOUND}; {@code PRINT_VARIANT_TYPE_NOT_FOUND};
     *         {@code OPTIMISTIC_LOCK}
     */
    @Transactional
    @Auditable(action = AuditAction.DELETE, resourceType = "product-print-variant-type", resourceId = "#variantId")
    public void automatic(UUID variantId, long version, String note, UUID actor) {
        PrintRuleHistory.ChangeSet changes = history.open(actor, note);
        PrintOptionService.VariantInfo variant = variant(variantId);
        PrintVariantType choice = manualTypes.findByVariant(variantId)
                .orElseThrow(() -> new BusinessException(ErrorCode.PRINT_VARIANT_TYPE_NOT_FOUND));
        if (choice.version() != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "Variant %s's print product type changed meanwhile".formatted(variant.sku()));
        }
        changes.deleted(PrintRuleHistory.Subject.variantType(variantId), PrintRuleRows.of(choice));
        manualTypes.delete(choice);
        changes.append();
    }

    // ---------------------------------------------------------------------------------------------

    /** The variants that belong to each type: by a template's resolution, or put in it by hand. */
    private Map<UUID, Set<UUID>> memberVariants() {
        Map<UUID, Set<UUID>> members = new LinkedHashMap<>();
        for (PrintOptionService.TemplateRule rule : options.everyTemplate()) {
            PrintProductType type = rule.resolution().type();
            if (type != null) {
                members.computeIfAbsent(type.id(), t -> new HashSet<>()).add(rule.variantId());
            }
        }
        for (PrintVariantType manual : manualTypes.findAll()) {
            members.computeIfAbsent(manual.printProductTypeId(), t -> new HashSet<>()).add(manual.variantId());
        }
        return members;
    }

    private static TemplateRef ref(PrintOptionService.TemplateRule rule) {
        return new TemplateRef(rule.templateId(), rule.code(), rule.name(), rule.active());
    }

    /** The shapes of the variant's templates' models; a template without a model of a print shape has none. */
    private List<PrintShape> modelShapes(UUID variantId) {
        List<PrintShape> shapes = new ArrayList<>();
        for (CustomizationTemplateJpaEntity t : templates.findByVariantIdOrderByCodeAsc(variantId)) {
            Map<String, Object> model = t.getModelParams();
            Object kind = model == null ? null : model.get("kind");
            if (kind instanceof String k) {
                PrintShape.ofKind(k).ifPresent(shapes::add);
            }
        }
        return shapes;
    }

    private void requireNameFree(String name, UUID excluding) {
        if (types.nameTaken(name, excluding)) {
            throw new BusinessException(ErrorCode.PRINT_PRODUCT_TYPE_NAME_TAKEN,
                    "Another print product type is named " + name,
                    List.of(new FieldError("name", "Another print product type is named " + name, "Taken")));
        }
    }

    /**
     * Each material is a print material of the type's shape (data, product owner 2026-12-20), ACTIVE unless the type
     * already took it before it went INACTIVE.
     */
    private void requireMaterialsKnown(PrintProductType type, Set<String> had) {
        List<String> materials = type.materials().stream().sorted().toList();
        for (int i = 0; i < materials.size(); i++) {
            String material = materials.get(i);
            printMaterials.requireUsable(type.shape(), material, had.contains(material), "materials[" + i + "]",
                    ErrorCode.PRINT_RULE_INVALID);
        }
    }

    /** Each material of an ACTIVE type is no other ACTIVE type's for its shape; every clash named. */
    private void requireMaterialsFree(PrintProductType type) {
        List<FieldError> clashes = new ArrayList<>();
        List<String> materials = type.materials().stream().sorted().toList();
        for (int i = 0; i < materials.size(); i++) {
            String material = materials.get(i);
            int at = i;
            types.activeTypeTaking(type.shape(), material, type.id()).ifPresent(other -> clashes.add(
                    new FieldError("materials[" + at + "]", "Print product type %s already takes %s"
                            .formatted(other, material), "Taken")));
        }
        if (!clashes.isEmpty()) {
            throw new BusinessException(ErrorCode.PRINT_PRODUCT_TYPE_MATERIAL_TAKEN,
                    clashes.get(0).message(), clashes);
        }
    }

    private PrintOptionService.VariantInfo variant(UUID variantId) {
        return variants.findById(variantId).map(PrintOptionService.VariantInfo::of)
                .orElseThrow(() -> new BusinessException(ErrorCode.VARIANT_NOT_FOUND));
    }

    private PrintProductType found(UUID id) {
        return types.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.PRINT_PRODUCT_TYPE_NOT_FOUND));
    }

    private PrintProductType locked(UUID id) {
        return types.findForUpdate(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.PRINT_PRODUCT_TYPE_NOT_FOUND));
    }
}
