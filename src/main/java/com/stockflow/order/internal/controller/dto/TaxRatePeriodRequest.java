package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * A VAT rate period as the Accountant types it. The rules (known class, 0 <= rate < 100, first day after today and not
 * after the last) are {@code TaxRatePeriod}'s, refused as {@code TAX_RATE_PERIOD_INVALID} with the fields at fault.
 */
@Schema(name = "TaxRatePeriodRequest")
public record TaxRatePeriodRequest(
        @Schema(description = "STANDARD, REDUCED or EXEMPT (ordering.tax_rate)") String taxClass,
        @Schema(description = "A percentage, 0 to under 100, two decimals at most") BigDecimal rate,
        @Schema(description = "First day, included; after today") LocalDate validFrom,
        @Schema(description = "Last day, included") LocalDate validTo,
        @Schema(description = "Optional, at most 500 characters (the decree, for instance)", nullable = true)
        String note) {
}
