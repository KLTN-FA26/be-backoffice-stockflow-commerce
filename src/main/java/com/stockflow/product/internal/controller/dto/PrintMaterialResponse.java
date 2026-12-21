package com.stockflow.product.internal.controller.dto;

import java.util.List;
import java.util.UUID;

/**
 * A print material and what uses it.
 *
 * @param templateCount the print configurations whose model is made of it
 * @param typeCodes     the print product types that take it
 */
public record PrintMaterialResponse(
        UUID id,
        String code,
        String shape,
        String name,
        String tone,
        String customerNote,
        int sortOrder,
        String status,
        long version,
        long templateCount,
        List<String> typeCodes
) {
}
