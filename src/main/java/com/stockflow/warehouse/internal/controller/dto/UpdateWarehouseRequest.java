package com.stockflow.warehouse.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

/**
 * No {@code prefix} and no {@code mapUnit}: both are fixed at registration (BR-13).
 *
 * @param version           the version the edit was based on, from the last read
 * @param utilizationFactor optional: absent keeps the current factor, so a client that does not know the capacity board
 *                          does not reset it
 * @param binClearanceMm    optional, absent keeps the current one. A decimal rather than an int so 10.5 is refused,
 *                          not cut to 10 by Jackson's float-to-int coercion
 */
@Schema(description = "A full replacement. Shrinking the map below what is on it answers 409 LAYOUT_OUT_OF_BOUNDS")
public record UpdateWarehouseRequest(
        @NotBlank @Size(max = 200) String name,
        @NotBlank @Size(max = 500) String address,
        @Size(max = 500) String returnAddress,
        @NotNull @Positive @Digits(integer = 7, fraction = 3) BigDecimal mapWidth,
        @NotNull @Positive @Digits(integer = 7, fraction = 3) BigDecimal mapHeight,
        @Schema(description = "The version from the last read; a stale one answers 409 OPTIMISTIC_LOCK")
        @PositiveOrZero long version,
        @Schema(description = "Share of the bins' volume the capacity board counts and putaway fills a bin to, 0.7 to "
                + "1 (0.85 is 85%; kltn-docs 06 §4.6, C43 as re-decided 2026-12-04). Absent keeps the current one",
                example = "0.85")
        @DecimalMin("0.7") @DecimalMax("1") @Digits(integer = 1, fraction = 4)
        BigDecimal utilizationFactor,
        @Schema(description = "Gap the trial packing keeps between cartons and to a bin's walls in this warehouse, "
                + "whole millimetres 0..50 (2026-12-04). Absent keeps the current one", example = "10")
        @DecimalMin("0") @DecimalMax("50") @Digits(integer = 2, fraction = 0)
        BigDecimal binClearanceMm
) {
}
