package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * What the Sales Manager sends to change the pricing settings (pricing plan 2026-12-03 sections 1 and 3). The bounds here
 * are the first line; the domain states them again with a message in the reader's language, and the table a third time.
 */
public final class PricingSettingRequests {

    private PricingSettingRequests() {
    }

    @Schema(name = "PriceApprovalSettingUpdateRequest", description = "The price-approval threshold, with the version "
            + "read; a save that changes nothing writes nothing")
    public record ThresholdUpdate(
            @Schema(description = "The version the screen read (optimistic lock)")
            @NotNull(message = "version is required") Long version,
            @Schema(description = "14 BR-10: percent below the reference a price may be without approval, [0, 100)")
            @NotNull(message = "thresholdPercent is required") BigDecimal thresholdPercent,
            @Schema(description = "Why, kept in the change log", nullable = true) @Size(max = 500) String note) {
    }

    @Schema(name = "PlateFeeDefaultCreateRequest", description = "A default plate fee for a product (or every product) "
            + "and a number of print colours (or any)")
    public record PlateFeeCreate(
            @Schema(description = "The catalogue product; null for every product", nullable = true) UUID productId,
            @Schema(description = "Print colours 1..12; null for any", nullable = true) @Min(1) @Max(12)
            Integer colourCount,
            @Schema(description = "VND excl. VAT, whole dong") @NotNull(message = "amount is required")
            @DecimalMin("0") @Digits(integer = 15, fraction = 0) BigDecimal amount,
            @Schema(description = "The plate fee's own VAT percent; null follows the STANDARD rate of the day",
                    nullable = true) BigDecimal taxRatePercent,
            @Schema(description = "Why, kept in the change log", nullable = true) @Size(max = 500) String note) {
    }

    @Schema(name = "PlateFeeDefaultUpdateRequest", description = "A new amount or VAT rate for a default plate fee")
    public record PlateFeeUpdate(
            @Schema(description = "The version the screen read") @NotNull(message = "version is required") Long version,
            @Schema(description = "VND excl. VAT, whole dong") @NotNull(message = "amount is required")
            @DecimalMin("0") @Digits(integer = 15, fraction = 0) BigDecimal amount,
            @Schema(description = "The plate fee's own VAT percent; null follows the STANDARD rate of the day",
                    nullable = true) BigDecimal taxRatePercent,
            @Schema(description = "Why, kept in the change log", nullable = true) @Size(max = 500) String note) {
    }
}
