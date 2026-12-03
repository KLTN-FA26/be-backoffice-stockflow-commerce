package com.stockflow.product.internal.controller.dto;

/** "Áp dụng cho mọi quy cách": how many variants (every one not OBSOLETE) now hold the values. */
public record DescriptiveValuesAppliedResponse(int variants) {
}
