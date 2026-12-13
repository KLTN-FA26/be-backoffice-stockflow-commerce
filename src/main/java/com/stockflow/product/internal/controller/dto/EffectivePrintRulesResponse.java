package com.stockflow.product.internal.controller.dto;

import com.stockflow.product.api.PrintOption;

import java.util.List;
import java.util.UUID;

/**
 * "Look a variant up": the effective print options of each of its templates, with where each value came from
 * ({@code options[].sources}: METHOD, MATRIX, EXCEPTION or TEMPLATE per field) and the cells that would be offered
 * but cannot be, with why ({@code incomplete}).
 */
public record EffectivePrintRulesResponse(
        UUID variantId,
        String sku,
        String variantName,
        UUID productId,
        List<Template> templates
) {

    /**
     * @param typeSource  MANUAL or AUTOMATIC; null when no ACTIVE type applies
     * @param typeProblem why no type applies: NO_MODEL, MANUAL_TYPE_INACTIVE, MANUAL_TYPE_OTHER_SHAPE, NO_ACTIVE_TYPE
     */
    public record Template(UUID templateId, String code, String name, boolean active, String printColor,
                           String shape, String material, UUID printProductTypeId, String productTypeCode,
                           String productTypeName, String typeSource, String typeProblem, UUID manualTypeId,
                           String manualTypeCode, List<PrintOption> options, List<Incomplete> incomplete) {
    }

    /**
     * @param problem NO_MODEL, VALUES, GEOMETRY (the merged geometry is not the shape's) or BAND (the frames do not fit
     *                this template's printable band: wider than its circumference, or half of it on two sides, or
     *                taller than it)
     */
    public record Incomplete(UUID printMethodId, String methodCode, String printLayout, String field,
                             String reason, String problem) {
    }
}
