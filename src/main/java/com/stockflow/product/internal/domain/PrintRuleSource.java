package com.stockflow.product.internal.domain;

/**
 * The tier an effective print rule's value came from (data design d step 8), shown on the admin "look a variant up"
 * so whoever reads a limit knows where to change it.
 */
public enum PrintRuleSource {
    /** The print method's own specification. */
    METHOD,
    /** The matrix cell of the template's print product type. */
    MATRIX,
    /** The variant's exception. */
    EXCEPTION
}
