package com.stockflow.product.internal.controller.dto;

import java.math.BigDecimal;
import java.util.UUID;

/** A variant's exception to one cell of a method's matrix; a value null follows the matrix cell. */
public record PrintVariantRuleResponse(
        UUID id,
        UUID variantId,
        String sku,
        UUID printMethodId,
        String methodCode,
        String methodName,
        String printLayout,
        boolean allowed,
        Integer maxColours,
        BigDecimal frameWidthMm,
        BigDecimal frameHeightMm,
        String seamMode,
        BigDecimal seamGapMm,
        BigDecimal safeTopMm,
        BigDecimal safeBottomMm,
        BigDecimal safeSideMm,
        BigDecimal bleedMm,
        String reason,
        long version
) {
}
