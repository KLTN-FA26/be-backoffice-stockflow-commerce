package com.stockflow.product.internal.domain;

import java.util.UUID;

/** One descriptive attribute a caller asks a product to declare, at its place in the list. */
public record DescriptiveSpec(UUID attributeId, int sortOrder) {
}
