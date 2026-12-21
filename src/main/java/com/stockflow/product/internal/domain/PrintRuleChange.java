package com.stockflow.product.internal.domain;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * One create, change or removal of the print configuration ({@code product.print_rule_changes}), append-only: who,
 * when, which tier and row, and the row before and after as the API shows it (camelCase keys). The rows of one admin
 * "Save" share {@code changeSetId}. It names its subject by id with no key to the row, so a removed row keeps its
 * history.
 *
 * <p>The constructor states {@code ck_print_rule_changes_subject} and {@code _shape} a second time: each tier names
 * exactly what identifies its row, a create has no "before", a removal no "after", and an update changes something.
 * Not {@code platform.audit_log}, which is purged, written outside the transaction and free text.</p>
 *
 * @param before the row before the change, null on a create
 * @param after  the row after the change, null on a removal
 * @param reason the editor's note, or null
 * @param printMaterialId tier {@code MATERIAL}: the material changed; null for every other tier
 */
public record PrintRuleChange(UUID id, UUID changeSetId, PrintRuleTier tier, PrintRuleChangeAction action,
                              UUID printMethodId, UUID printProductTypeId, UUID variantId, PrintLayout layout,
                              Map<String, Object> before, Map<String, Object> after, String reason, UUID changedBy,
                              Instant changedAt, UUID printMaterialId) {

    /** A change of any tier but {@code MATERIAL}. */
    @SuppressWarnings("java:S107") // one argument per column of the log row
    public PrintRuleChange(UUID id, UUID changeSetId, PrintRuleTier tier, PrintRuleChangeAction action,
                           UUID printMethodId, UUID printProductTypeId, UUID variantId, PrintLayout layout,
                           Map<String, Object> before, Map<String, Object> after, String reason, UUID changedBy,
                           Instant changedAt) {
        this(id, changeSetId, tier, action, printMethodId, printProductTypeId, variantId, layout, before, after,
                reason, changedBy, changedAt, null);
    }

    public PrintRuleChange {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(changeSetId, "changeSetId");
        Objects.requireNonNull(tier, "tier");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(changedBy, "changedBy");
        Objects.requireNonNull(changedAt, "changedAt");
        boolean method = printMethodId != null;
        boolean type = printProductTypeId != null;
        boolean variant = variantId != null;
        boolean placed = layout != null;
        boolean material = printMaterialId != null;
        boolean subjectFits = !material && switch (tier) {
            case METHOD -> method && !type && !variant && !placed;
            case PRODUCT_TYPE -> type && !method && !variant && !placed;
            case MATRIX_CELL -> method && type && placed && !variant;
            case VARIANT_RULE -> variant && method && placed && !type;
            case VARIANT_TYPE -> variant && !method && !type && !placed;
            case MATERIAL -> false;
        } || tier == PrintRuleTier.MATERIAL && material && !method && !type && !variant && !placed;
        if (!subjectFits) {
            throw new IllegalArgumentException("A " + tier + " change names exactly what identifies its row");
        }
        boolean shapeFits = switch (action) {
            case CREATE -> before == null && after != null;
            case DELETE -> before != null && after == null;
            case UPDATE -> before != null && after != null && !before.equals(after);
        };
        if (!shapeFits) {
            throw new IllegalArgumentException("A " + action + " has the wrong rows before and after");
        }
        // A row's JSON has nulls (a method without a customer note); Map.copyOf refuses them.
        before = before == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(before));
        after = after == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(after));
        if (reason != null && reason.isBlank()) {
            reason = null;
        }
    }
}
