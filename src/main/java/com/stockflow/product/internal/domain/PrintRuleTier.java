package com.stockflow.product.internal.domain;

/**
 * Which tier of the print configuration a history row is about
 * ({@code ck_print_rule_changes_tier}).
 */
public enum PrintRuleTier {
    METHOD,
    PRODUCT_TYPE,
    MATRIX_CELL,
    VARIANT_RULE,
    VARIANT_TYPE,
    /** A print material (product owner, 2026-12-20: materials are data). */
    MATERIAL
}
