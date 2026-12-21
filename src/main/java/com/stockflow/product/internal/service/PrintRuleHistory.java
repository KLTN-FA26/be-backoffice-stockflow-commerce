package com.stockflow.product.internal.service;

import com.stockflow.common.id.Identifiers;
import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.domain.PrintRuleChange;
import com.stockflow.product.internal.domain.PrintRuleChangeAction;
import com.stockflow.product.internal.domain.PrintRuleChangeRepository;
import com.stockflow.product.internal.domain.PrintRuleTier;
import com.stockflow.product.internal.domain.PrintRules;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Writes the history of the print configuration ({@code product.print_rule_changes}, plan §3.3) in the transaction of
 * the change: one {@link ChangeSet} per admin "Save", its rows sharing the change set's id, who and when. An update
 * whose row did not change writes nothing, so a save that changes nothing leaves no trace.
 */
@Component
public class PrintRuleHistory {

    /** {@code print_rule_changes.reason}: the editor's note. */
    private static final int NOTE_MAX = 500;

    private final PrintRuleChangeRepository changes;
    private final Clock clock;

    PrintRuleHistory(PrintRuleChangeRepository changes, Clock clock) {
        this.changes = changes;
        this.clock = clock;
    }

    /** What a history row is about: the ids {@code ck_print_rule_changes_subject} asks of its tier. */
    public record Subject(PrintRuleTier tier, UUID printMethodId, UUID printProductTypeId, UUID variantId,
                          PrintLayout layout, UUID printMaterialId) {

        Subject(PrintRuleTier tier, UUID printMethodId, UUID printProductTypeId, UUID variantId, PrintLayout layout) {
            this(tier, printMethodId, printProductTypeId, variantId, layout, null);
        }

        public static Subject material(UUID materialId) {
            return new Subject(PrintRuleTier.MATERIAL, null, null, null, null, materialId);
        }

        public static Subject method(UUID methodId) {
            return new Subject(PrintRuleTier.METHOD, methodId, null, null, null);
        }

        public static Subject productType(UUID typeId) {
            return new Subject(PrintRuleTier.PRODUCT_TYPE, null, typeId, null, null);
        }

        public static Subject cell(UUID methodId, UUID typeId, PrintLayout layout) {
            return new Subject(PrintRuleTier.MATRIX_CELL, methodId, typeId, null, layout);
        }

        public static Subject variantRule(UUID variantId, UUID methodId, PrintLayout layout) {
            return new Subject(PrintRuleTier.VARIANT_RULE, methodId, null, variantId, layout);
        }

        public static Subject variantType(UUID variantId) {
            return new Subject(PrintRuleTier.VARIANT_TYPE, null, null, variantId, null);
        }
    }

    /**
     * Opens the rows of one save.
     *
     * @param actor the user saving; {@code changed_by} names an {@code identity.app_user}
     * @param note  the editor's note, optional, at most 500 characters
     */
    public ChangeSet open(UUID actor, String note) {
        Objects.requireNonNull(actor, "actor");
        String reason = note == null || note.isBlank() ? null : note.strip();
        if (reason != null && reason.length() > NOTE_MAX) {
            throw PrintRules.invalid("note", "Size", "A note is at most " + NOTE_MAX + " characters");
        }
        return new ChangeSet(Identifiers.newId(), actor, clock.instant(), reason);
    }

    /** The rows of one save, appended together by {@link #append}. */
    public final class ChangeSet {

        private final UUID id;
        private final UUID actor;
        private final Instant at;
        private final String reason;
        private final List<PrintRuleChange> rows = new ArrayList<>();

        private ChangeSet(UUID id, UUID actor, Instant at, String reason) {
            this.id = id;
            this.actor = actor;
            this.at = at;
            this.reason = reason;
        }

        public void created(Subject subject, Map<String, Object> after) {
            add(subject, PrintRuleChangeAction.CREATE, null, after);
        }

        /** Nothing is written when the row is as it was. */
        public void updated(Subject subject, Map<String, Object> before, Map<String, Object> after) {
            if (!before.equals(after)) {
                add(subject, PrintRuleChangeAction.UPDATE, before, after);
            }
        }

        public void deleted(Subject subject, Map<String, Object> before) {
            add(subject, PrintRuleChangeAction.DELETE, before, null);
        }

        public boolean isEmpty() {
            return rows.isEmpty();
        }

        public UUID id() {
            return id;
        }

        /** Writes the rows, in the caller's transaction. */
        public void append() {
            changes.appendAll(List.copyOf(rows));
        }

        private void add(Subject s, PrintRuleChangeAction action, Map<String, Object> before,
                         Map<String, Object> after) {
            rows.add(new PrintRuleChange(Identifiers.newId(), id, s.tier(), action, s.printMethodId(),
                    s.printProductTypeId(), s.variantId(), s.layout(), before, after, reason, actor, at,
                    s.printMaterialId()));
        }
    }
}
