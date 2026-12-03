package com.stockflow.catalog.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * One card of {@code GET /api/v1/catalog/variants}: a variant page (kltn-docs 13 chốt lại 2026-12-02). No price and
 * no stock (13 BR-04, BR-11).
 */
public record CatalogVariantCardResponse(
        UUID variantId,
        UUID productId,
        String sku,
        @Schema(description = "The variant page's slug: GET /api/v1/catalog/variants/{slug}") String slug,
        @Schema(description = "Product · variant") String title,
        String seoTitle,
        @Schema(description = "The variant's lead image, of the kind its gallery returns; absent without one")
        String primaryImageUrl) {}
