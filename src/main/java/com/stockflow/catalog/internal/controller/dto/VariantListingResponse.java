package com.stockflow.catalog.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.UUID;

/**
 * A variant's storefront content and publication (kltn-docs 13 BR-19). {@code onStorefront}: what a customer sees now
 * - the product PUBLISHED, the variant ACTIVE and marked; marked but not on the storefront = waiting for the product.
 * {@code slugLocked}: it has been on the storefront once, the slug never changes again.
 */
public record VariantListingResponse(
        UUID productId,
        UUID variantId,
        String sku,
        String name,
        @Schema(description = "DRAFT, ACTIVE, BLOCKED or OBSOLETE") String status,
        String productStatus,
        String slug,
        String seoTitle,
        String seoDescription,
        boolean published,
        Instant publishedAt,
        String publishedBy,
        boolean onStorefront,
        boolean slugLocked,
        long version) {}
