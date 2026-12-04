package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** The pricing settings and their change logs as the screen reads them (pricing plan 2026-12-03 sections 1 and 3). */
public final class PricingSettingResponses {

    private PricingSettingResponses() {
    }

    @Schema(name = "PriceApprovalSettingResponse", description = "The price-approval threshold in force (14 BR-10)")
    public record ThresholdResponse(
            BigDecimal thresholdPercent,
            long version,
            @Schema(description = "When it last changed; null while it is the default", nullable = true)
            Instant updatedAt,
            @Schema(description = "Who changed it last; null while it is the default", nullable = true)
            String updatedByName) {
    }

    @Schema(name = "PriceApprovalSettingChangeResponse", description = "One logged change: who, when, from, to, why")
    public record ThresholdChangeResponse(
            UUID id,
            Instant changedAt,
            UUID changedById,
            String changedByName,
            BigDecimal thresholdBefore,
            BigDecimal thresholdAfter,
            @Schema(nullable = true) String note) {
    }

    @Schema(name = "PlateFeeDefaultResponse", description = "One default plate fee")
    public record PlateFeeResponse(
            UUID id,
            @Schema(description = "null: every product", nullable = true) UUID productId,
            @Schema(nullable = true) String productCode,
            @Schema(nullable = true) String productName,
            @Schema(description = "null: any number of colours", nullable = true) Integer colourCount,
            BigDecimal amount,
            @Schema(description = "The row's own VAT percent; null follows the STANDARD rate of the day",
                    nullable = true) BigDecimal taxRatePercent,
            long version,
            Instant updatedAt,
            @Schema(nullable = true) String updatedByName) {
    }

    @Schema(name = "PlateFeeDefaultChangeResponse", description = "One create, change or removal of a default plate fee")
    public record PlateFeeChangeResponse(
            UUID id,
            UUID plateFeeDefaultId,
            @Schema(allowableValues = {"CREATE", "UPDATE", "DELETE"}) String action,
            @Schema(nullable = true) UUID productId,
            @Schema(nullable = true) Integer colourCount,
            @Schema(nullable = true) BigDecimal amountBefore,
            @Schema(nullable = true) BigDecimal amountAfter,
            @Schema(nullable = true) BigDecimal taxRateBefore,
            @Schema(nullable = true) BigDecimal taxRateAfter,
            Instant changedAt,
            UUID changedById,
            String changedByName,
            @Schema(nullable = true) String note) {
    }

    @Schema(name = "PlateFeeLookupResponse", description = "What a SKU's plate-fee line starts from")
    public record PlateFeeLookupResponse(
            String sku,
            @Schema(description = "The SKU's product; null for a SKU that is not a customer's own", nullable = true)
            UUID productId,
            @Schema(nullable = true) Integer colourCount,
            @Schema(description = "The default that applies; null when none does (Sales enter the amount)",
                    nullable = true) UUID defaultId,
            @Schema(nullable = true) BigDecimal amount,
            @Schema(description = "The rate the line takes: the default's own, else the STANDARD rate of the day")
            BigDecimal taxRatePercent,
            boolean taxRateFromDefault) {
    }
}
