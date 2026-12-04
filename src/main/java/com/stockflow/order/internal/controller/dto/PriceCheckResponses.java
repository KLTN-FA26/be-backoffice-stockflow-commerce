package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * The reference and floor price of each line Sales are typing (pricing plan 2026-12-03 section 1; 14 BR-10, D111), per
 * piece as the quote stores it and per carton as Sales type it.
 */
public final class PriceCheckResponses {

    private PriceCheckResponses() {
    }

    @Schema(name = "PriceCheckLineResponse")
    public record LineResponse(
            String sku,
            int cartons,
            int unitsPerCarton,
            @Schema(description = "CUSTOMER_PRICE or STANDARD_PRICE; null without a reference", nullable = true)
            String referenceSource,
            @Schema(nullable = true) BigDecimal referenceUnitPrice,
            @Schema(nullable = true) BigDecimal referenceCartonPrice,
            @Schema(description = "The lowest price per piece that does not need the Sales Manager", nullable = true)
            BigDecimal floorUnitPrice,
            @Schema(nullable = true) BigDecimal floorCartonPrice,
            @Schema(nullable = true) BigDecimal enteredCartonPrice,
            @Schema(nullable = true) BigDecimal enteredUnitPrice,
            @Schema(description = "False when the carton price does not divide by its pieces (the save refuses it)")
            boolean cartonPriceDivisible,
            @Schema(description = "Percent below the reference, 2 decimals, negative above", nullable = true)
            BigDecimal discountPercent,
            @Schema(allowableValues = {"WITHIN", "BELOW_FLOOR", "NO_REFERENCE", "NOT_PRICED"}) String verdict,
            boolean needsApproval) {
    }

    @Schema(name = "PriceCheckResponse", description = "Per line: the reference, the floor and the verdict")
    public record Response(UUID customerId, BigDecimal thresholdPercent, boolean needsApproval,
                           List<LineResponse> lines) {
    }
}
