package com.stockflow.product.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.UUID;

/**
 * One row of {@code GET /api/v1/variants}: a catalogue variant with what a list shows of the product it belongs to.
 * The product fields are absent only if that product row vanished between the two reads.
 */
public record VariantListItemResponse(
        UUID variantId,
        @Schema(example = "LY-GIAY-DEMO-12OZ") String sku,
        String name,
        @Schema(description = "DRAFT, PUBLISHED, UNPUBLISHED or OBSOLETE") String status,
        boolean defaultVariant,
        Instant createdAt,
        Instant lastModifiedAt,
        UUID productId,
        String productCode,
        String productName,
        String productStatus,
        String productKind,
        String brandName,
        String categoryName) {
}
