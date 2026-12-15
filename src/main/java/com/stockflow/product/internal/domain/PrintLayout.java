package com.stockflow.product.internal.domain;

/**
 * Where on a product a print method prints ({@code ck_print_method_rules_layout} and the same check on
 * every table that names a layout). A new layout is code (the studio's geometry, the preflight) plus a migration that
 * widens those checks.
 */
public enum PrintLayout {
    ONE_SIDE,
    TWO_SIDES,
    FULL_WRAP
}
