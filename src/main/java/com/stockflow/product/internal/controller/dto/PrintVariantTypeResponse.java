package com.stockflow.product.internal.controller.dto;

import java.util.UUID;

/** The print product type a variant was put in by hand. */
public record PrintVariantTypeResponse(
        UUID id,
        UUID variantId,
        String sku,
        UUID printProductTypeId,
        String productTypeCode,
        String productTypeName,
        String productTypeStatus,
        long version
) {
}
