package com.stockflow.order.internal.domain;

/**
 * The layer of the margin policy a markup pair came from (ADR-0021; BR-Q05), the most specific winning: a SKU's own
 * band on its cost sheet (per break, or for every break), then the print product type's pair, then the company default.
 * The names are those of {@code margin_policy_change.layer}.
 */
public enum MarginLayer {
    /** Layer (a): the company default, always there. */
    DEFAULT,
    /** Layer (b): the pair of the SKU's print product type, while that type is ACTIVE. */
    PRODUCT_TYPE,
    /** Layer (c): the Sales Manager's band on the SKU's cost sheet in force, with a reason. */
    SKU
}
