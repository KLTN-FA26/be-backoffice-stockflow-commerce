package com.stockflow.product.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.product.api.PrintMaterialFacts;
import com.stockflow.product.internal.domain.PrintConfigStatus;
import com.stockflow.product.internal.domain.PrintMaterial;
import com.stockflow.product.internal.domain.PrintMaterialRepository;
import com.stockflow.product.internal.domain.PrintMaterialTone;
import com.stockflow.product.internal.domain.PrintProductType;
import com.stockflow.product.internal.domain.PrintProductTypeRepository;
import com.stockflow.product.internal.domain.PrintRuleRows;
import com.stockflow.product.internal.domain.PrintRules;
import com.stockflow.product.internal.domain.PrintShape;
import com.stockflow.product.internal.repository.PrintMaterialJpaRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Print materials as data (product owner, 2026-12-20): what a 3D model's print meshes are made of
 * ({@code stock:<code>}) and a print product type takes. The two rules that depend on a material read its base
 * ({@link PrintMaterialTone}), never its code, so a new material is a new row and no release.
 *
 * <p>A code names one material of each shape: a bag's {@code kraft-white} paper and a box's {@code kraft-white} board
 * are two rows, so a code alone finds nothing here. Code and shape never change; a material is never deleted. INACTIVE:
 * no new model may use it (a print configuration saved with a model of it is refused, as a type taking it newly is),
 * what already uses it keeps working. A change of base changes how every design on the material is counted, so it needs
 * a reason. Every write appends its history row (tier {@code MATERIAL}).</p>
 */
@Service
public class PrintMaterialService {

    private final PrintMaterialRepository materials;
    private final PrintMaterialJpaRepository counts;
    private final PrintProductTypeRepository types;
    private final PrintRuleHistory history;

    PrintMaterialService(PrintMaterialRepository materials, PrintMaterialJpaRepository counts,
                         PrintProductTypeRepository types, PrintRuleHistory history) {
        this.materials = materials;
        this.counts = counts;
        this.types = types;
        this.history = history;
    }

    /**
     * A material and what uses it.
     *
     * @param templateCount the print configurations whose model is made of it
     * @param typeCodes     the print product types that take it, by code
     */
    public record View(PrintMaterial material, long templateCount, List<String> typeCodes) {
    }

    @Transactional(readOnly = true)
    public List<View> list(PrintConfigStatus status) {
        Map<Key, Long> templates = templateCounts();
        List<PrintProductType> all = types.findAll();
        return materials.findAll().stream()
                .filter(m -> status == null || m.status() == status)
                .map(m -> view(m, templates, all))
                .toList();
    }

    @Transactional(readOnly = true)
    public View get(UUID id) {
        return view(found(id), templateCounts(), types.findAll());
    }

    /**
     * A new, ACTIVE material.
     *
     * @throws BusinessException {@code PRINT_RULE_INVALID}; {@code PRINT_MATERIAL_CODE_TAKEN},
     *         {@code PRINT_MATERIAL_NAME_TAKEN}
     */
    @Transactional
    @Auditable(action = AuditAction.CREATE, resourceType = "product-print-material",
            resourceId = "#result?.material().id()")
    public View create(String code, PrintShape shape, String name, PrintMaterialTone tone, String customerNote,
                       Integer sortOrder, String note, UUID actor) {
        PrintRuleHistory.ChangeSet changes = history.open(actor, note);
        PrintMaterial material = PrintMaterial.create(Identifiers.newId(), code, shape, name, tone,
                blankToNull(customerNote), Objects.requireNonNullElse(sortOrder, 0));
        if (materials.existsByShapeAndCode(material.shape(), material.code())) {
            String reason = "Another %s print material has the code %s".formatted(material.shape(), material.code());
            throw new BusinessException(ErrorCode.PRINT_MATERIAL_CODE_TAKEN, reason,
                    List.of(new FieldError("code", reason, "Taken")));
        }
        requireNameFree(material.name(), null);
        PrintMaterial saved = materials.save(material);
        changes.created(PrintRuleHistory.Subject.material(saved.id()), PrintRuleRows.of(saved));
        changes.append();
        return new View(saved, 0, List.of());
    }

    /**
     * Name, base, customer note and sort order; each left out (null) keeps the stored value, an empty customer note
     * clears it. Code and shape never change. A new base needs a reason ({@code note}): every design on the material is
     * counted again by it.
     *
     * @throws BusinessException {@code PRINT_MATERIAL_NOT_FOUND}; {@code OPTIMISTIC_LOCK}; {@code PRINT_RULE_INVALID};
     *         {@code PRINT_MATERIAL_NAME_TAKEN}
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "product-print-material", resourceId = "#id")
    public View update(UUID id, long version, String name, PrintMaterialTone tone, String customerNote,
                       Integer sortOrder, String note, UUID actor) {
        PrintRuleHistory.ChangeSet changes = history.open(actor, note);
        PrintMaterial material = locked(id);
        Map<String, Object> before = PrintRuleRows.of(material);
        String oldName = material.name();
        String newName = Objects.requireNonNullElse(name, oldName);
        PrintMaterialTone newTone = Objects.requireNonNullElse(tone, material.tone());
        if (newTone != material.tone() && (note == null || note.isBlank())) {
            throw PrintRules.invalid("note", "NotBlank",
                    "Changing a material's base changes how every design on it is counted: say why");
        }
        material.update(version, newName, newTone,
                customerNote == null ? material.customerNote() : blankToNull(customerNote),
                Objects.requireNonNullElse(sortOrder, material.sortOrder()));
        if (!newName.equalsIgnoreCase(oldName)) {
            requireNameFree(newName, id);
        }
        changes.updated(PrintRuleHistory.Subject.material(id), before, PrintRuleRows.of(material));
        PrintMaterial saved = changes.isEmpty() ? material : materials.save(material);
        changes.append();
        return view(saved, templateCounts(), types.findAll());
    }

    /** Usable again on new models and new type materials. */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "product-print-material", resourceId = "#id")
    public View activate(UUID id, long version, String note, UUID actor) {
        return switchTo(id, version, PrintConfigStatus.ACTIVE, note, actor);
    }

    /** No new model and no type newly takes it; what already uses it keeps working. */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "product-print-material", resourceId = "#id")
    public View deactivate(UUID id, long version, String note, UUID actor) {
        return switchTo(id, version, PrintConfigStatus.INACTIVE, note, actor);
    }

    /**
     * The material {@code code} for a model or a type of {@code shape}: it exists and is for that shape, and is ACTIVE
     * unless {@code alreadyUsed} (a configuration or type that had it keeps it after it went INACTIVE).
     *
     * @throws BusinessException {@code errorCode} naming {@code field}
     */
    @Transactional(readOnly = true)
    public PrintMaterial requireUsable(PrintShape shape, String code, boolean alreadyUsed, String field,
                                       ErrorCode errorCode) {
        PrintMaterial material = materials.findByShapeAndCode(shape, code).orElse(null);
        String reason = null;
        if (material == null) {
            String others = materials.findByCode(code).stream().map(m -> m.shape().name())
                    .collect(Collectors.joining(" or a "));
            reason = others.isEmpty()
                    ? "There is no print material " + code + "; the print materials list the codes a model may use"
                    : "Print material %s is for a %s, not a %s".formatted(code, others, shape);
        } else if (!material.isActive() && !alreadyUsed) {
            reason = "Print material " + code + " is no longer used";
        }
        if (reason != null) {
            throw new BusinessException(errorCode, reason, List.of(new FieldError(field, reason, "PrintMaterial")));
        }
        return material;
    }

    /**
     * What the rules read of the material a model names; a code the catalogue does not know for the model's shape
     * reads as neither base.
     */
    @Transactional(readOnly = true)
    public PrintMaterialFacts facts(Key material) {
        return materials.findByShapeAndCode(material.shape(), material.code()).map(PrintMaterialService::facts)
                .orElseGet(() -> PrintMaterialFacts.unknown(material.code()));
    }

    static PrintMaterialFacts facts(PrintMaterial material) {
        return new PrintMaterialFacts(material.code(), material.name(), material.tone().name(),
                material.customerNote());
    }

    private View switchTo(UUID id, long version, PrintConfigStatus target, String note, UUID actor) {
        PrintRuleHistory.ChangeSet changes = history.open(actor, note);
        PrintMaterial material = locked(id);
        material.requireVersion(version);
        if (material.status() != target) {
            Map<String, Object> before = PrintRuleRows.of(material);
            if (target == PrintConfigStatus.ACTIVE) {
                material.activate(version);
            } else {
                material.deactivate(version);
            }
            changes.updated(PrintRuleHistory.Subject.material(id), before, PrintRuleRows.of(material));
            material = materials.save(material);
            changes.append();
        }
        return view(material, templateCounts(), types.findAll());
    }

    private static View view(PrintMaterial material, Map<Key, Long> templates, List<PrintProductType> all) {
        List<String> typeCodes = all.stream()
                .filter(t -> t.shape() == material.shape() && t.materials().contains(material.code()))
                .map(PrintProductType::code).sorted().toList();
        return new View(material, templates.getOrDefault(new Key(material.shape(), material.code()), 0L), typeCodes);
    }

    /** What names a material: a code alone may be a bag's and a box's. */
    record Key(PrintShape shape, String code) {
    }

    private Map<Key, Long> templateCounts() {
        Map<Key, Long> counted = new HashMap<>();
        for (Object[] row : counts.templateCounts()) {
            counted.put(new Key(PrintShape.valueOf((String) row[0]), (String) row[1]), ((Number) row[2]).longValue());
        }
        return counted;
    }

    private void requireNameFree(String name, UUID excluding) {
        if (materials.nameTaken(name, excluding)) {
            throw new BusinessException(ErrorCode.PRINT_MATERIAL_NAME_TAKEN, "Another print material is named " + name,
                    List.of(new FieldError("name", "Another print material is named " + name, "Taken")));
        }
    }

    private static String blankToNull(String text) {
        return text == null || text.isBlank() ? null : text.strip();
    }

    private PrintMaterial found(UUID id) {
        return materials.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.PRINT_MATERIAL_NOT_FOUND));
    }

    private PrintMaterial locked(UUID id) {
        return materials.findForUpdate(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.PRINT_MATERIAL_NOT_FOUND));
    }
}
