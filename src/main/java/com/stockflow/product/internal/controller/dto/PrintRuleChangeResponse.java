package com.stockflow.product.internal.controller.dto;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * One row of the print rules' history: rows of one save share {@code changeSetId}. {@code before} is null on a
 * CREATE, {@code after} on a DELETE; both are the row's columns in camelCase.
 */
public record PrintRuleChangeResponse(
        UUID id,
        UUID changeSetId,
        String tier,
        String action,
        UUID printMethodId,
        String printMethodCode,
        UUID printProductTypeId,
        String printProductTypeCode,
        UUID variantId,
        String variantSku,
        String printLayout,
        Map<String, Object> before,
        Map<String, Object> after,
        String reason,
        Instant changedAt,
        UUID changedById,
        String changedByName,
        UUID printMaterialId,
        String printMaterialCode
) {
}
