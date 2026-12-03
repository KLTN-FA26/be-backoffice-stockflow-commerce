package com.stockflow.product.internal.domain;

import java.util.Objects;
import java.util.UUID;

/**
 * A descriptive attribute a product declares (owned by {@link ProductAttributeSet}). Its values are each variant's own
 * (kltn-docs 13 chốt lại 2026-12-04): the product says which attributes describe it, a variant says what they are.
 */
public record DescriptiveAttribute(UUID id, UUID attributeId, int sortOrder) {

    public DescriptiveAttribute {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(attributeId, "attributeId");
    }
}
