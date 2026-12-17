package com.stockflow.product.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.util.List;

/**
 * A print method's specification and, optionally, its whole matrix: the create form and the one "Save" of the edit
 * screen. On a save, every field left out keeps the stored value, {@code customerNote} sent empty removes the note,
 * and {@code cells} left out keeps the matrix while {@code cells} sent (even empty) replaces it whole.
 * {@code minOrderQuantity} and {@code leadTimeDays} sent as 0 remove the figure, as an empty note removes the note: a
 * JSON null cannot be told from a field left out.
 */
@Schema(description = "A print method's specification and matrix")
public record PrintMethodRequest(
        @Schema(example = "PAD", description = "Create only; A-Z, 0-9 and _; never changes")
        String code,
        @Schema(description = "Save only: the version read")
        Long version,
        @Schema(example = "In tampon")
        String name,
        @Schema(example = "SPOT", description = "SPOT, PROCESS or PROCESS_SPOT")
        String inkMode,
        Integer maxColours,
        Boolean whiteInk,
        Boolean whiteCounts,
        Boolean whiteUnderbase,
        @Schema(example = "SOLID", description = "SOLID, TINT or PHOTO")
        String toneMode,
        BigDecimal minLineMm,
        BigDecimal minTextPt,
        BigDecimal minReverseLineMm,
        BigDecimal minReverseTextPt,
        Boolean specialInks,
        @Schema(example = "BLOCK", description = "BLOCK or REVIEW; default BLOCK")
        String overLimitPolicy,
        @Schema(example = "FLAT_DEVELOPED", description = "FLAT_DEVELOPED or RECT_MEDIAN; default FLAT_DEVELOPED")
        String taperedCupArtwork,
        @Schema(description = "Shown to customers; empty removes it")
        String customerNote,
        Integer sortOrder,
        @Schema(description = "Pieces, above 0; the fewest an order of the method should be. Shown and flagged, never "
                + "priced. Left out keeps it; 0 removes it (not declared)", example = "1000")
        Integer minOrderQuantity,
        @Schema(description = "Working days printing takes, 1-365. Shown only. Left out keeps it; 0 removes it",
                example = "5")
        Integer leadTimeDays,
        @Schema(description = "REUSABLE (a plate set is kept to print again) or PER_RUN (made for every run). Left out "
                + "keeps it; a new method keeps its plates", example = "REUSABLE")
        String plateReuse,
        @Schema(description = "REUSABLE only: months a plate set is kept after its last production, 1-120. Left out "
                + "keeps it; 0 removes the limit", example = "18")
        Integer plateIdleMonths,
        @Schema(description = "REUSABLE only: pieces a plate set prints before it is worn out, at least 1. Left out "
                + "keeps it; 0 removes the limit")
        Long plateLifeUnits,
        @Schema(description = "Left out: the matrix is kept; sent: it is replaced whole")
        List<PrintCellRequest> cells,
        @Schema(description = "Why, kept in the history; at most 500 characters")
        String note
) {
}
