package com.stockflow.product.api;

/**
 * Whether a SKU may be put on a <b>new</b> quote or order line (kltn-docs 01 BR-04, chốt lại 2026-12-04, vòng đời
 * mới): its product is {@code PUBLISHED}, the SKU is {@code ACTIVE} and - for a customer's own SKU - the catalogue
 * variant its design is drawn on is {@code PUBLISHED}. Anything else names the reason, which the screen puts next to
 * the line; the four reasons are the ones kltn-docs 01 §3 Output names.
 *
 * <p>It is not asked of a line that is already open: an order already running goes on whatever happened to the product
 * since - its production orders, receipts and picking included (kltn-docs 01 BR-04, BR-14). The parents' statuses never
 * change the customer's SKU's own (01 §5.3): it only cannot be sold while one of them is not published.</p>
 */
public enum Purchasability {
    PURCHASABLE,
    /** The product is a draft or has been unpublished: no new quotes or orders until it is published again. */
    PRODUCT_NOT_PUBLISHED,
    PRODUCT_DISCONTINUED,
    /**
     * The catalogue variant is not {@code PUBLISHED}: for a customer's own SKU, the variant it is printed on (the SKU
     * keeps its own status and sells again once the variant is published again); for a variant's own SKU, the variant.
     */
    VARIANT_NOT_PUBLISHED,
    /** The customer's SKU itself is not {@code ACTIVE} (blocked or retired), or no variant or customer's SKU carries it. */
    SKU_NOT_ACTIVE;

    public boolean isPurchasable() {
        return this == PURCHASABLE;
    }
}
