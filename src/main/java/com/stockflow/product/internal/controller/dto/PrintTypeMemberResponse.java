package com.stockflow.product.internal.controller.dto;

import java.util.List;
import java.util.UUID;

/**
 * A variant that belongs to a print product type. {@code source} MANUAL (put in it by hand) or AUTOMATIC (its template
 * model's shape and material); {@code templates} are the variant's templates that resolve to the type.
 */
public record PrintTypeMemberResponse(
        UUID variantId,
        String sku,
        String variantName,
        UUID productId,
        String source,
        List<TemplateRef> templates
) {

    public record TemplateRef(UUID templateId, String code, String name, boolean active) {
    }
}
