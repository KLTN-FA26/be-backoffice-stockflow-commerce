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
     * primary image URL and the ACTIVE variants of each. A product that is not published, or unknown, has no
     * entry. Never a price or a stock figure.
     */
    Map<UUID, PublishedProductCard> cards(Set<UUID> productIds);

    /**
     * The product page's facts of a published product (ADR-0013): description HTML, brand, category and the ACTIVE
     * variants with their options, descriptions and their own descriptive attributes (13 chốt lại 2026-12-04). {@code NOT_FOUND} for a product that is
     * not published, or unknown.
     */
    StorefrontProduct storefront(UUID productId);

    /** The product's row version: the catalog projects a product at this revision. {@code PRODUCT_NOT_FOUND}. */
    long revision(UUID productId);

    void publish(UUID productId);

    void unpublish(UUID productId);

    /**
     * The lead image URL of every marked variant of these published products, by variant id, in one query: the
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
     * Marks a variant to go on the storefront (13 BR-19, Q13): its product approved or published, the variant ACTIVE,
     * with at least one published image of its own. No print template needed (Q14). Marking a marked one is a no-op.
     */
    VariantCommerce publishVariant(UUID productId, UUID variantId);

    /** Takes a variant off the storefront; never blocks its designs, its customers' SKUs, quotes or orders. */
    VariantCommerce unpublishVariant(UUID productId, UUID variantId);
}
