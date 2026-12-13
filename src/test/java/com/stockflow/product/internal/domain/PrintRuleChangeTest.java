package com.stockflow.product.internal.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ck_print_rule_changes_subject and _shape, stated a second time on the history record. */
class PrintRuleChangeTest {

    private static final UUID METHOD = UUID.randomUUID();
    private static final UUID TYPE = UUID.randomUUID();
    private static final UUID VARIANT = UUID.randomUUID();

    private static PrintRuleChange change(PrintRuleTier tier, PrintRuleChangeAction action, UUID method, UUID type,
                                          UUID variant, PrintLayout layout, Map<String, Object> before,
                                          Map<String, Object> after) {
        return new PrintRuleChange(UUID.randomUUID(), UUID.randomUUID(), tier, action, method, type, variant, layout,
                before, after, null, UUID.randomUUID(), Instant.now());
    }

    @Test
    void eachTierNamesExactlyWhatIdentifiesItsRow() {
        Map<String, Object> row = Map.of("frameWidthMm", 60);
        assertThat(change(PrintRuleTier.MATRIX_CELL, PrintRuleChangeAction.CREATE, METHOD, TYPE, null,
                PrintLayout.ONE_SIDE, null, row).tier()).isEqualTo(PrintRuleTier.MATRIX_CELL);
        assertThatThrownBy(() -> change(PrintRuleTier.MATRIX_CELL, PrintRuleChangeAction.CREATE, METHOD, TYPE, null,
                null, null, row)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> change(PrintRuleTier.VARIANT_TYPE, PrintRuleChangeAction.CREATE, METHOD, null,
                VARIANT, null, null, row)).isInstanceOf(IllegalArgumentException.class);
        assertThat(change(PrintRuleTier.VARIANT_RULE, PrintRuleChangeAction.DELETE, METHOD, null, VARIANT,
                PrintLayout.FULL_WRAP, row, null).action()).isEqualTo(PrintRuleChangeAction.DELETE);
    }

    @Test
    void aCreateHasNoRowBeforeAndAnUpdateChangesSomething() {
        Map<String, Object> three = Map.of("maxColours", 3);
        assertThatThrownBy(() -> change(PrintRuleTier.METHOD, PrintRuleChangeAction.CREATE, METHOD, null, null, null,
                three, Map.of("maxColours", 4))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> change(PrintRuleTier.METHOD, PrintRuleChangeAction.UPDATE, METHOD, null, null, null,
                three, Map.of("maxColours", 3))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> change(PrintRuleTier.METHOD, PrintRuleChangeAction.DELETE, METHOD, null, null, null,
                null, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aRowMayHoldNullValues() {
        Map<String, Object> before = new HashMap<>();
        before.put("customerNote", null);
        before.put("maxColours", 3);
        PrintRuleChange update = change(PrintRuleTier.METHOD, PrintRuleChangeAction.UPDATE, METHOD, null, null, null,
                before, Map.of("customerNote", "Đơn nhỏ", "maxColours", 3));
        assertThat(update.before()).containsEntry("customerNote", null);
    }
}
