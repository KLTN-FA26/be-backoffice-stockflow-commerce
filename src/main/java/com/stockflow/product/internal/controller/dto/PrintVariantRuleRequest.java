package com.stockflow.product.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * A variant's exception to one matrix cell (variant, method, layout): written whole - the values are as sent, a value
 * left out follows the matrix cell.
 */
@Schema(description = "A variant's exception to one cell of a method's matrix")
public record PrintVariantRuleRequest(
        @NotNull(message = "variantId is required")
        UUID variantId,
        @NotNull(message = "printMethodId is required")
        UUID printMethodId,
        @NotNull(message = "printLayout is required")
        @Schema(example = "ONE_SIDE")
        String printLayout,
        @NotNull(message = "allowed is required")
        @Schema(description = "false switches the cell off for the variant (then no value may be sent)")
        Boolean allowed,
        Integer maxColours,
        BigDecimal frameWidthMm,
        BigDecimal frameHeightMm,
        String seamMode,
        BigDecimal seamGapMm,
        BigDecimal safeTopMm,
        BigDecimal safeBottomMm,
        BigDecimal safeSideMm,
        BigDecimal bleedMm,
        @Schema(description = "Required, at most 200 characters")
        String reason,
        @Schema(description = "The version of the exception read; left out when there was none")
        Long version,
        @Schema(description = "Why, kept in the history; at most 500 characters")
        String note
) {
}
