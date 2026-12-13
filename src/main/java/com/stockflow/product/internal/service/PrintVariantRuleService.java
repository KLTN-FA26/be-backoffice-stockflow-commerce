package com.stockflow.product.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.product.internal.domain.PrintCellValues;
import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.domain.PrintMethod;
import com.stockflow.product.internal.domain.PrintMethodRepository;
import com.stockflow.product.internal.domain.PrintRuleRows;
import com.stockflow.product.internal.domain.PrintVariantRule;
import com.stockflow.product.internal.domain.PrintVariantRuleRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * A variant's exceptions to the matrix (design-3d-print plan §3.2 tier 3): switch a cell off for one variant, switch
 * one on that its type does not have, or override a value - always with the reason. Written one cell at a time, each
 * write with its history row ({@link PrintRuleHistory}).
 *
 * <p>An exception is not checked against the variant's current shape when it is written: the variant's type may change
 * afterwards. The effective rule checks the merged values and reports an incomplete one (plan c5); the admin's "look a
 * variant up" shows it.</p>
 */
@Service
public class PrintVariantRuleService {

    private final PrintVariantRuleRepository rules;
    private final PrintMethodRepository methods;
    private final PrintOptionService options;
    private final PrintRuleHistory history;

    PrintVariantRuleService(PrintVariantRuleRepository rules, PrintMethodRepository methods,
                            PrintOptionService options, PrintRuleHistory history) {
        this.rules = rules;
        this.methods = methods;
        this.options = options;
        this.history = history;
    }

    /** An exception with the names of its variant and method. */
    public record View(PrintVariantRule rule, PrintOptionService.VariantInfo variant, String methodCode,
                       String methodName) {
    }

    /** The exceptions of a variant, of a method, of both, or every one; by SKU, method, layout. */
    @Transactional(readOnly = true)
    public List<View> list(UUID variantId, UUID printMethodId) {
        List<PrintVariantRule> found = variantId != null ? rules.findByVariant(variantId)
                : printMethodId != null ? rules.findByMethod(printMethodId) : rules.findAll();
        List<PrintVariantRule> filtered = found.stream()
                .filter(r -> printMethodId == null || r.printMethodId().equals(printMethodId))
                .toList();
        return views(filtered);
    }

    /**
     * Writes the exception of one cell (variant, method, layout): a new one, or new values and reason for the one
     * there. A write that changes nothing writes nothing.
     *
     * @param version the version of the exception the editor read; null when they read none (a new exception)
     * @throws BusinessException {@code VARIANT_NOT_FOUND}, {@code PRINT_METHOD_NOT_FOUND}; {@code PRINT_METHOD_INACTIVE};
     *         {@code PRINT_RULE_INVALID} (reason, values, a cell switched off with values); {@code OPTIMISTIC_LOCK}
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "product-print-variant-rule", resourceId = "#variantId")
    public View put(UUID variantId, UUID printMethodId, PrintLayout layout, boolean allowed, PrintCellValues values,
                    String reason, Long version, String note, UUID actor) {
        PrintRuleHistory.ChangeSet changes = history.open(actor, note);
        PrintOptionService.VariantInfo variant = variant(variantId);
        PrintMethod method = methods.findById(printMethodId)
                .orElseThrow(() -> new BusinessException(ErrorCode.PRINT_METHOD_NOT_FOUND));
        if (!method.isActive()) {
            throw new BusinessException(ErrorCode.PRINT_METHOD_INACTIVE,
                    "Print method %s is inactive: it gives no option to change".formatted(method.code()));
        }
        Optional<PrintVariantRule> existing = rules.findCell(variantId, printMethodId, layout);
        PrintVariantRule saved;
        if (existing.isPresent()) {
            PrintVariantRule rule = existing.get();
            if (version == null) {
                throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                        "An exception for this cell was saved meanwhile; read it again");
            }
            Map<String, Object> before = PrintRuleRows.of(rule);
            rule.change(version, allowed, values, reason);
            changes.updated(PrintRuleHistory.Subject.variantRule(variantId, printMethodId, layout), before,
                    PrintRuleRows.of(rule));
            saved = changes.isEmpty() ? rule : rules.save(rule);
        } else {
            if (version != null) {
                throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                        "The exception for this cell was removed meanwhile");
            }
            // The rehydration constructor, not switchOff: a cell switched off with values must be refused, not cleared.
            PrintVariantRule rule = allowed
                    ? PrintVariantRule.allow(Identifiers.newId(), variantId, printMethodId, layout, values, reason)
                    : new PrintVariantRule(Identifiers.newId(), variantId, printMethodId, layout, false, values,
                    reason, 0L);
            saved = rules.save(rule);
            changes.created(PrintRuleHistory.Subject.variantRule(variantId, printMethodId, layout),
                    PrintRuleRows.of(saved));
        }
        changes.append();
        return new View(saved, variant, method.code(), method.spec().name());
    }

    /**
     * Removes an exception: the cell follows the matrix again.
     *
     * @throws BusinessException {@code PRINT_VARIANT_RULE_NOT_FOUND}; {@code OPTIMISTIC_LOCK}
     */
    @Transactional
    @Auditable(action = AuditAction.DELETE, resourceType = "product-print-variant-rule", resourceId = "#id")
    public void delete(UUID id, long version, String note, UUID actor) {
        PrintRuleHistory.ChangeSet changes = history.open(actor, note);
        PrintVariantRule rule = rules.findById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.PRINT_VARIANT_RULE_NOT_FOUND));
        rule.requireVersion(version);
        changes.deleted(PrintRuleHistory.Subject.variantRule(rule.variantId(), rule.printMethodId(), rule.layout()),
                PrintRuleRows.of(rule));
        rules.delete(rule);
        changes.append();
    }

    private List<View> views(List<PrintVariantRule> found) {
        if (found.isEmpty()) {
            return List.of();
        }
        Map<UUID, PrintMethod> byId = methods.findAll().stream()
                .collect(Collectors.toMap(PrintMethod::id, m -> m));
        Map<UUID, PrintOptionService.VariantInfo> named = options.variantsById(found.stream()
                .map(PrintVariantRule::variantId).collect(Collectors.toSet()));
        return found.stream()
                .map(r -> {
                    PrintMethod m = byId.get(r.printMethodId());
                    return new View(r, named.get(r.variantId()), m == null ? null : m.code(),
                            m == null ? null : m.spec().name());
                })
                .sorted(Comparator.comparing((View v) -> v.variant() == null ? "" : v.variant().sku())
                        .thenComparing(v -> v.methodCode() == null ? "" : v.methodCode())
                        .thenComparing(v -> v.rule().layout()))
                .toList();
    }

    private PrintOptionService.VariantInfo variant(UUID variantId) {
        Map<UUID, PrintOptionService.VariantInfo> found = options.variantsById(List.of(variantId));
        PrintOptionService.VariantInfo variant = found.get(variantId);
        if (variant == null) {
            throw new BusinessException(ErrorCode.VARIANT_NOT_FOUND);
        }
        return variant;
    }
}
