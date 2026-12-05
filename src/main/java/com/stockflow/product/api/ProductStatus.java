package com.stockflow.product.api;

/**
 * Product master lifecycle (kltn-docs 01 §5.1, chốt lại 2026-12-04, vòng đời mới).
 *
 * <p>Public because {@code ProductSummary} carries it. The transitions stay private to the module —
 * {@link #canTransitionTo} is exposed so a caller can ask, but only {@code product} may actually
 * move a row.</p>
 *
 * <pre>
 *   DRAFT ──publish──▶ PUBLISHED ◀──publish again── UNPUBLISHED
 *                          └──────unpublish──────────▶   │
 *   DRAFT, PUBLISHED and UNPUBLISHED ──discontinue──▶ DISCONTINUED
 * </pre>
 *
 * <p>There is no submission and no approval any more (kltn-docs 01 §4.4, owner decision 2026-12-04): the Sales
 * Manager or the System Admin publishes a draft directly, and what submitting used to check (category, brand, tax
 * class) is checked when publishing. {@code PENDING_APPROVAL}, {@code APPROVED} and {@code INACTIVE} are gone with
 * it: V20270316000100 moved every row off them, so unlike other historical constants they are not kept here - the
 * product's history keeps them as text ({@code product_change_log.from_status}), never as this enum.</p>
 */
public enum ProductStatus {

    /** Being set up; master data editable; nothing else may use it yet. */
    DRAFT,

    /**
     * On the storefront through its PUBLISHED variants; designs, customers' SKUs, quotes and orders may use it.
     * A published product with no published variant shows nothing yet (kltn-docs 01 §4.5 step 1).
     */
    PUBLISHED,

    /**
     * Taken off the storefront with a reason (kltn-docs 01 §4.9 step 1): no new design, design submission, customer
     * SKU, quote or order; orders already running go on, their production orders included (BR-04). Its variants and
     * images can still be maintained, and it may be published again.
     */
    UNPUBLISHED,

    /** Terminal. Kept for the order and production order history that references it — nothing leaves this state. */
    DISCONTINUED;

    /**
     * The transition table, as one exhaustive switch — same pattern as {@code order.api.OrderStatus}.
     * Adding a status forces every branch here to be revisited.
     */
    public boolean canTransitionTo(ProductStatus target) {
        return switch (this) {
            case DRAFT -> target == PUBLISHED || target == DISCONTINUED;
            case PUBLISHED -> target == UNPUBLISHED || target == DISCONTINUED;
            case UNPUBLISHED -> target == PUBLISHED || target == DISCONTINUED;
            case DISCONTINUED -> false;
        };
    }
}
