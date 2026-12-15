package com.stockflow.product.internal.controller.dto;

import java.util.UUID;

/**
 * A template that belongs to no ACTIVE print product type, so it offers only what a variant exception switches on.
 * {@code problem}: NO_MODEL, MANUAL_TYPE_INACTIVE, MANUAL_TYPE_OTHER_SHAPE or NO_ACTIVE_TYPE.
 */
public record UnmatchedPrintTemplateResponse(
        UUID templateId,
        String code,
        String name,
        boolean active,
        UUID variantId,
        String sku,
        String variantName,
        UUID productId,
        String shape,
        String material,
        String problem,
        UUID manualTypeId,
        String manualTypeCode,
        int optionCount
) {
}
