package com.stockflow.product.api;

import java.time.Instant;
import java.util.UUID;

/**
 * A catalogue variant's storefront content and publication (kltn-docs 13 BR-18, BR-19, owner decisions Q13-Q17 of
 * 2026-12-02). {@code publishedAt} null = not marked; marked but its product not PUBLISHED = waiting for the product.
 * {@code firstPublishedAt} set = the slug is frozen. {@code status} is the variant's (DRAFT, ACTIVE, BLOCKED,
 * OBSOLETE), {@code productStatus} its product's.
 */
public record VariantCommerce(
        UUID productId,
        UUID variantId,
        String sku,
        String name,
        String status,
        ProductStatus productStatus,
        String slug,
        String seoTitle,
        String seoDescription,
        Instant publishedAt,
        String publishedBy,
        Instant firstPublishedAt,
        long version) {
}
