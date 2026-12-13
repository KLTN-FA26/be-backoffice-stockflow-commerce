package com.stockflow.product.internal.controller.dto;

import java.util.List;
import java.util.UUID;

/** A print product type and how many variants belong to it now, by hand or by the automatic match. */
public record PrintProductTypeResponse(
        UUID id,
        String code,
        String shape,
        String name,
        int sortOrder,
        List<String> materials,
        String status,
        long version,
        long variantCount
) {
}
