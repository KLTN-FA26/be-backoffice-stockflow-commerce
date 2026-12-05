package com.stockflow.product.api;

import java.time.Instant;
import java.util.UUID;

/**
 * A catalogue variant's storefront content and publication (kltn-docs 13 BR-18, BR-19; 01 §5.2, chốt lại 2026-12-04,
 * vòng đời mới). {@code status} is the variant's (DRAFT, PUBLISHED, UNPUBLISHED, OBSOLETE): the storefront "mark" of
 * 2026-12-02 is the status now, so {@code publishedAt} is set exactly while it is PUBLISHED. {@code unpublishedCause}
 * is PRODUCT (its product was unpublished) or OWN (someone unpublished it) while UNPUBLISHED, else null.
 * {@code firstPublishedAt} set = the slug is frozen. {@code productStatus} is its product's.
 */
public record VariantCommerce(
        UUID productId,
        UUID variantId,
        String sku,
        String name,
        String status,
        String unpublishedCause,
        ProductStatus productStatus,
        String slug,
        String seoTitle,
        String seoDescription,
        Instant publishedAt,
        String publishedBy,
        Instant firstPublishedAt,
        long version) {
}
