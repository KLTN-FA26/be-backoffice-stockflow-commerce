package com.stockflow.catalog.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.UUID;

/**
 * A variant's storefront content and publication (kltn-docs 13 BR-19). {@code onStorefront}: what a customer sees now
 * - the product PUBLISHED and the variant PUBLISHED (kltn-docs 01 §5, chốt lại 2026-12-04). {@code published} is the
 * variant's status PUBLISHED; {@code unpublishedCause} says why an UNPUBLISHED one is: PRODUCT or OWN.
 * {@code slugLocked}: it has been on the storefront once, the slug never changes again.
 */
public record VariantListingResponse(
        UUID productId,
        UUID variantId,
        String sku,
        String name,
        @Schema(description = "DRAFT, PUBLISHED, UNPUBLISHED or OBSOLETE") String status,
        String productStatus,
        String slug,
        String seoTitle,
        String seoDescription,
        boolean published,
        Instant publishedAt,
        String publishedBy,
        boolean onStorefront,
        boolean slugLocked,
        long version,
        @Schema(description = "PRODUCT or OWN while UNPUBLISHED, absent otherwise") String unpublishedCause) {}
