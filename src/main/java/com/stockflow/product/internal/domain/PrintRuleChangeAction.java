package com.stockflow.product.internal.domain;

/**
 * What a history row records ({@code ck_print_rule_changes_action}); switching on or off is an
 * {@code UPDATE} of the status.
 */
public enum PrintRuleChangeAction {
    CREATE,
    UPDATE,
    DELETE
}
