package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** What the screens send for the shipping fee policy by distance band x m3 (pricing plan 2026-12-03 section 2). */
public final class FreightDistancePolicyRequests {

    private FreightDistancePolicyRequests() {
    }

    @Schema(name = "FreightDistanceBandRequest", description = "One band, by where it ends: it starts where the previous "
            + "one ended (the first at 0 km), so bands cannot leave a gap or overlap")
    public record Band(
            @Schema(description = "A, B, C ... (1-10 capital letters or digits)") @NotNull String code,
            @Schema(description = "Where it ends, inclusive, one decimal; null for the last band only", nullable = true)
            BigDecimal toKm,
            @Schema(description = "VND per drop (per delivery batch)") @NotNull BigDecimal dropFee,
            @Schema(description = "VND per m3") @NotNull BigDecimal pricePerM3,
            @Schema(description = "VND per km beyond the band's start; last band only, optional", nullable = true)
            BigDecimal pricePerExtraKm) {
    }

    @Schema(name = "FreightDistancePolicySaveRequest", description = "A new version of the policy; a save whose figures "
            + "equal those in force writes nothing")
    public record Save(
            @Schema(description = "The version number the screen read") @NotNull Integer versionNo,
            @NotEmpty @Size(max = 10) List<@Valid @NotNull Band> bands,
            @Schema(description = "VND: no batch costs less") @NotNull BigDecimal minimumFee,
            @Schema(description = "VND: each batch's fee is rounded up to a multiple of this") @NotNull
            BigDecimal roundingStep,
            @Schema(description = "Why the policy changes (required: the versions are the change log)")
            @NotNull @Size(max = 500) String note) {
    }

    @Schema(name = "FreightEstimateBatchRequest", description = "One delivery batch: its m3, or its cartons by SKU")
    public record Batch(
            @Schema(nullable = true) BigDecimal volumeM3,
            @Schema(description = "Cartons by SKU; the m3 is worked out from each SKU's carton size", nullable = true)
            Map<String, Integer> cartons) {
    }

    @Schema(name = "FreightEstimateRequest", description = "The batches to price, and where they go: the warehouse and "
            + "the delivery point (road distance from Goong), or a band chosen by hand when there is no distance")
    public record Estimate(
            @Schema(nullable = true) UUID warehouseId,
            @Schema(description = "The delivery address's point, as a Goong suggestion gave it", nullable = true)
            BigDecimal latitude,
            @Schema(nullable = true) BigDecimal longitude,
            @Schema(description = "GOONG or PIN", nullable = true) String geoSource,
            @Schema(description = "A band chosen by hand; when given, no distance is asked", nullable = true)
            String bandCode,
            @NotEmpty @Size(max = 50) List<@NotNull Batch> batches) {
    }

    @Schema(name = "FreightOriginRequest", description = "Where a warehouse's trucks leave from, set once: a Goong "
            + "suggestion picked or the map pin dragged")
    public record Origin(
            @Schema(description = "Null: only a warehouse with no point can be set (409 FREIGHT_ORIGIN_LOCKED "
                    + "otherwise)", nullable = true)
            Long version,
            @Schema(nullable = true) @Size(max = 500) String address,
            @NotNull BigDecimal latitude,
            @NotNull BigDecimal longitude,
            @Schema(description = "GOONG (a Goong suggestion picked) or PIN (the map pin dragged)") @NotNull
            String geoSource) {
    }
}
