package com.stockflow.product.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * A print method with its matrix and its usage. {@code usage.designs}, {@code usage.pendingReviews} and
 * {@code usage.warehouses} are null while the module that knows them does not answer: unknown, not 0.
 */
public record PrintMethodResponse(
        UUID id,
        String code,
        String name,
        String status,
        long version,
        String inkMode,
        int maxColours,
        boolean whiteInk,
        boolean whiteCounts,
        boolean whiteUnderbase,
        String toneMode,
        BigDecimal minLineMm,
        BigDecimal minTextPt,
        BigDecimal minReverseLineMm,
        BigDecimal minReverseTextPt,
        boolean specialInks,
        String overLimitPolicy,
        String taperedCupArtwork,
        String customerNote,
        int sortOrder,
        @Schema(description = "Pieces; null = not declared. Descriptive, never priced") Integer minOrderQuantity,
        @Schema(description = "Working days; null = not declared. Descriptive") Integer leadTimeDays,
        @Schema(description = "REUSABLE or PER_RUN") String plateReuse,
        @Schema(description = "REUSABLE only: months a plate set is kept after its last production; null = no limit")
        Integer plateIdleMonths,
        @Schema(description = "REUSABLE only: pieces a plate set prints; null = no limit") Long plateLifeUnits,
        List<Cell> cells,
        Usage usage
) {

    /** {@code maxColours} as stored (null: the method's); {@code effectiveMaxColours} what the cell allows. */
    public record Cell(UUID id, UUID printProductTypeId, String productTypeCode, String productTypeName,
                       String shape, String printLayout, Integer maxColours, int effectiveMaxColours,
                       BigDecimal frameWidthMm, BigDecimal frameHeightMm, String seamMode, BigDecimal seamGapMm,
                       BigDecimal safeTopMm, BigDecimal safeBottomMm, BigDecimal safeSideMm, BigDecimal bleedMm,
                       long version) {
    }

    /** @param variants the variants whose active template offers the method */
    public record Usage(long variants, Long designs, Long pendingReviews, Long warehouses) {
    }
}
