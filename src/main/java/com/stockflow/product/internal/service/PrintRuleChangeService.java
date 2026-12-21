package com.stockflow.product.internal.service;

import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.Specs;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.domain.PrintMaterial;
import com.stockflow.product.internal.domain.PrintMaterialRepository;
import com.stockflow.product.internal.domain.PrintMethod;
import com.stockflow.product.internal.domain.PrintMethodRepository;
import com.stockflow.product.internal.domain.PrintProductType;
import com.stockflow.product.internal.domain.PrintProductTypeRepository;
import com.stockflow.product.internal.domain.PrintRuleTier;
import com.stockflow.product.internal.entity.PrintRuleChangeJpaEntity;
import com.stockflow.product.internal.repository.PrintRuleChangeJpaRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The history tab of the print methods screen (plan §3.3): who changed which tier of the print rules, when, from what
 * to what. A ledger keeps its own order, newest first ({@code ix_print_rule_changes_at}), not the list default.
 */
@Service
public class PrintRuleChangeService {

    private static final Sort NEWEST_FIRST = Sort.by(Sort.Order.desc("changedAt"), Sort.Order.desc("id"));

    private final PrintRuleChangeJpaRepository changes;
    private final PrintMethodRepository methods;
    private final PrintProductTypeRepository types;
    private final PrintMaterialRepository materials;
    private final PrintOptionService options;
    private final IdentityService identity;

    PrintRuleChangeService(PrintRuleChangeJpaRepository changes, PrintMethodRepository methods,
                           PrintProductTypeRepository types, PrintMaterialRepository materials,
                           PrintOptionService options, IdentityService identity) {
        this.changes = changes;
        this.methods = methods;
        this.types = types;
        this.materials = materials;
        this.options = options;
        this.identity = identity;
    }

    /** What to show; every filter optional. */
    public record Filter(UUID printMethodId, UUID printProductTypeId, UUID variantId, PrintRuleTier tier,
                         PrintLayout layout, UUID printMaterialId) {

        public Filter(UUID printMethodId, UUID printProductTypeId, UUID variantId, PrintRuleTier tier,
                      PrintLayout layout) {
            this(printMethodId, printProductTypeId, variantId, tier, layout, null);
        }
    }

    /**
     * One row of the history with the names of what it is about. {@code before} is null on a create, {@code after} on
     * a removal.
     */
    public record ChangeView(UUID id, UUID changeSetId, PrintRuleTier tier, String action, UUID printMethodId,
                             String printMethodCode, UUID printProductTypeId, String printProductTypeCode,
                             UUID variantId, String variantSku, PrintLayout layout, Map<String, Object> before,
                             Map<String, Object> after, String reason, Instant changedAt, UUID changedById,
                             String changedByName, UUID printMaterialId, String printMaterialCode) {
    }

    /** A page of the history, newest first; the names come in one statement per kind. */
    @Transactional(readOnly = true)
    public Page<ChangeView> changes(Filter filter, int page, int size) {
        Specification<PrintRuleChangeJpaEntity> spec = Specification.allOf(
                optional("printMethodId", filter.printMethodId()),
                optional("printProductTypeId", filter.printProductTypeId()),
                optional("variantId", filter.variantId()),
                optional("tier", filter.tier()),
                optional("layout", filter.layout()),
                optional("printMaterialId", filter.printMaterialId()));
        Page<PrintRuleChangeJpaEntity> found = changes.findAll(spec, Pages.of(page, size, NEWEST_FIRST));
        Set<UUID> people = found.getContent().stream().map(PrintRuleChangeJpaEntity::getChangedBy)
                .collect(Collectors.toSet());
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identity.displayNames(people);
        Map<UUID, String> methodCodes = methods.findAll().stream()
                .collect(Collectors.toMap(PrintMethod::id, PrintMethod::code));
        Map<UUID, String> typeCodes = types.findAll().stream()
                .collect(Collectors.toMap(PrintProductType::id, PrintProductType::code));
        Map<UUID, String> materialCodes = materials.findAll().stream()
                .collect(Collectors.toMap(PrintMaterial::id, PrintMaterial::code));
        Map<UUID, PrintOptionService.VariantInfo> variants = options.variantsById(found.getContent().stream()
                .map(PrintRuleChangeJpaEntity::getVariantId).filter(Objects::nonNull).collect(Collectors.toSet()));
        return found.map(c -> new ChangeView(c.getId(), c.getChangeSetId(), c.getTier(), c.getAction().name(),
                c.getPrintMethodId(), methodCodes.get(c.getPrintMethodId()), c.getPrintProductTypeId(),
                typeCodes.get(c.getPrintProductTypeId()), c.getVariantId(),
                c.getVariantId() == null || !variants.containsKey(c.getVariantId()) ? null
                        : variants.get(c.getVariantId()).sku(),
                c.getLayout(), c.getBefore(), c.getAfter(), c.getReason(), c.getChangedAt(), c.getChangedBy(),
                names.get(c.getChangedBy()), c.getPrintMaterialId(), materialCodes.get(c.getPrintMaterialId())));
    }

    /**
     * An equality filter only when the value is there - for a filter, not a scope, so {@link Specs#eq}'s "all rows
     * for null" is what is wanted here.
     */
    private static Specification<PrintRuleChangeJpaEntity> optional(String attribute, Object value) {
        return Specs.eq(attribute, value);
    }
}
