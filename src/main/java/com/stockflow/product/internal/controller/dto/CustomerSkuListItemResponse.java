package com.stockflow.product.internal.controller.dto;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;

/**
 * A customer's own SKU as its back-office list and detail pages show it: the fields every SKU listing carries, flat, and
 * the product and source variant beside it, so a page of several products' SKUs needs no lookup.
 */
public record CustomerSkuListItemResponse(
        @JsonUnwrapped CustomerSkuResponse sku,
        @Schema(description = "When the design was approved and the SKU issued") Instant createdAt,
        @Schema(description = "When it was retired; null unless OBSOLETE") Instant obsoletedAt,
        @Schema(example = "LY-GIAY-DEMO") String productCode,
        String productName,
        @Schema(description = "DRAFT, PUBLISHED, UNPUBLISHED or DISCONTINUED") String productStatus,
        @Schema(description = "The source variant's status - DRAFT, PUBLISHED, UNPUBLISHED or OBSOLETE; the SKU is "
                + "ordered only while it is PUBLISHED") String sourceStatus) {
}
