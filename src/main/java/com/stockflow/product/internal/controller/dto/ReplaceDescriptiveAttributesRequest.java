package com.stockflow.product.internal.controller.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import java.util.List;
import java.util.UUID;

/**
 * The whole list of descriptive attributes a product declares. Their values are each variant's own
 * ({@link ReplaceDescriptiveValuesRequest}, kltn-docs 13 chốt lại 2026-12-04).
 */
public record ReplaceDescriptiveAttributesRequest(
        @NotNull(message = "attributes is required")
        List<@NotNull(message = "an entry must not be null") @Valid Entry> attributes
) {

    public record Entry(
            @NotNull(message = "attributeId is required")
            UUID attributeId,

            Integer sortOrder
    ) {
    }
}
