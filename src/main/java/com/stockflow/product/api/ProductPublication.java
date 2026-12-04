package com.stockflow.product.api;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public interface ProductPublication {
    PublicationProduct lock(UUID productId);

    PublicationProduct read(UUID productId);

    Set<UUID> published(Set<UUID> productIds);

    /** Keyset page of canonical publications, including products with no catalog snapshot yet. */
    List<UUID> publishedPage(UUID after, int size);

    List<PublishedProductImage> publishedImages(UUID productId);

    /**
     * The list-card data of many published products, in two queries whatever the number asked for: the
     * primary image URL and the PUBLISHED variants of each. A product that is not published, or unknown, has no
     * entry. Never a price or a stock figure.
     */
    Map<UUID, PublishedProductCard> cards(Set<UUID> productIds);

    /**
     * The product page's facts of a published product (ADR-0013): description HTML, brand, category and the PUBLISHED
     * variants with their options, descriptions and their own descriptive attributes (13 chốt lại 2026-12-04). {@code NOT_FOUND} for a product that is
     * not published, or unknown.
     */
    StorefrontProduct storefront(UUID productId);

    /** The product's row version: the catalog projects a product at this revision. {@code PRODUCT_NOT_FOUND}. */
    long revision(UUID productId);

    /**
     * DRAFT or UNPUBLISHED → PUBLISHED (kltn-docs 01 §4.5 step 1, §4.9 step 2, chốt lại 2026-12-04, vòng đời mới): the
     * product needs a category, a brand and a tax class ({@code PRODUCT_CATEGORY_REQUIRED},
     * {@code PRODUCT_BRAND_REQUIRED}, {@code PRODUCT_DETAILS_REQUIRED}, each with its field error), never a published
     * variant, and publishes none of its DRAFT variants. Published again, every variant that was unpublished because the
     * product was comes back if it still may be published on its own; the ids of those that may not (no published image
     * of their own any more, kltn-docs open question G19) are returned, and they stay UNPUBLISHED. Publishing a
     * PUBLISHED product changes nothing; a DISCONTINUED one is {@code INVALID_PRODUCT_STATUS_TRANSITION}.
     */
    List<UUID> publish(UUID productId);

    /**
     * PUBLISHED → UNPUBLISHED with a reason (1..500 characters, {@code VALIDATION_FAILED} with a field error on
     * {@code reason}; kltn-docs 01 §4.9 step 1): every PUBLISHED variant becomes UNPUBLISHED because of the product, in
     * the same transaction. Orders already running are not touched. Any other status is
     * {@code INVALID_PRODUCT_STATUS_TRANSITION}.
     */
    void unpublish(UUID productId, String reason);

    /**
     * The lead image URL of every PUBLISHED variant of these published products, by variant id, in one query: the
     * variant's own gallery order (primary, then sort order, then id), the URL its gallery returns. A variant with no
     * image has no entry. For the storefront's variant cards (kltn-docs 13 chốt lại 2026-12-02).
     */
    Map<UUID, String> variantImageUrls(Set<UUID> productIds);

    /** A catalogue variant's storefront content and publication by its id alone; empty for an unknown id. */
    java.util.Optional<VariantCommerce> variantCommerceOf(UUID variantId);

    /**
     * The product of the variant with this storefront slug, whether the variant is on the storefront or not (a slug is
     * kept when it comes off); empty for a slug no variant has. For the "no longer available" page (13 Q8).
     */
    java.util.Optional<UUID> productOfVariantSlug(String slug);

    /** A variant's storefront content and publication (kltn-docs 13 BR-19); {@code NOT_FOUND} if not of the product. */
    VariantCommerce variantCommerce(UUID productId, UUID variantId);

    /**
     * Edits a variant's slug and SEO, read at {@code version} (13 BR-18). The slug comes normalised; once the variant
     * has been on the storefront it cannot change ({@code CONFLICT}); taken by another variant is
     * {@code CATALOG_SLUG_EXISTS}.
     */
    VariantCommerce editVariantCommerce(UUID productId, UUID variantId, long version, String slug, String seoTitle,
                                        String seoDescription);

    /**
     * DRAFT or UNPUBLISHED → PUBLISHED (kltn-docs 01 §4.5 step 2, 13 BR-19, chốt lại 2026-12-04, vòng đời mới): its
     * product PUBLISHED ({@code PRODUCT_NOT_PUBLISHED}), at least one published image of its own
     * ({@code PRODUCT_GALLERY_REQUIRED}). No print template needed (Q14). Publishing a published one is a no-op; an
     * OBSOLETE one is {@code INVALID_VARIANT_TRANSITION}. The first publication freezes its SKU and axis values.
     */
    VariantCommerce publishVariant(UUID productId, UUID variantId);

    /**
     * PUBLISHED → UNPUBLISHED, the variant's own decision (cause {@code OWN}, no reason; kltn-docs 01 §4.5 step 3): off
     * the storefront, no new design, design submission or customer's SKU on it, its customers' SKUs not quoted or
     * ordered; orders already running go on. One unpublished because of its product is made {@code OWN}, so the
     * product's next publication leaves it off. A DRAFT or OBSOLETE one is {@code INVALID_VARIANT_TRANSITION}.
     */
    VariantCommerce unpublishVariant(UUID productId, UUID variantId);
}
