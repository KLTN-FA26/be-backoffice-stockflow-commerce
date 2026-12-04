package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The shipping fee policy by distance band x m3 and its estimates, as the screens read them (plan 2026-12-03 §2). */
public final class FreightDistancePolicyResponses {

    private FreightDistancePolicyResponses() {
    }

    @Schema(name = "FreightDistanceBandResponse", description = "One band: the first [0, toKm], every later one "
            + "(fromKm, toKm], the last open")
    public record Band(int bandNo, String code, BigDecimal fromKm, @Schema(nullable = true) BigDecimal toKm,
                       BigDecimal dropFee, BigDecimal pricePerM3,
                       @Schema(nullable = true) BigDecimal pricePerExtraKm) {
    }

    @Schema(name = "FreightDistancePolicyResponse", description = "One version of the policy")
    public record Policy(UUID id, int versionNo, List<Band> bands, BigDecimal minimumFee, BigDecimal roundingStep,
                         @Schema(nullable = true) String note, Instant savedAt,
                         @Schema(description = "null for version 1, which the migration wrote", nullable = true)
                         String savedByName) {
    }

    @Schema(name = "FreightEstimateBatchResponse", description = "One batch as priced, as the customer will see it")
    public record BatchFee(int batchNo, BigDecimal volumeM3, BigDecimal dropFee, BigDecimal volumeFee,
                           BigDecimal extraKmFee, BigDecimal subtotal, boolean minimumApplied, BigDecimal fee) {
    }

    @Schema(name = "FreightEstimateResponse", description = "The fee of the batches, excl. VAT - or why there is none "
            + "yet: with no distance and no band chosen, Sales choose a band")
    public record Estimate(
            UUID policyId,
            @Schema(description = "ROAD, NO_ORIGIN, NO_DESTINATION, UNAVAILABLE; null when the band was chosen by hand",
                    nullable = true) String distanceStatus,
            @Schema(nullable = true) BigDecimal distanceKm,
            @Schema(nullable = true) Integer policyVersionNo,
            @Schema(nullable = true) String bandCode,
            boolean bandChosenByHand,
            @Schema(nullable = true) BigDecimal minimumFee,
            @Schema(nullable = true) BigDecimal roundingStep,
            List<BatchFee> batches,
            @Schema(description = "Sum of the batches' fees; null when there is no estimate", nullable = true)
            BigDecimal total) {
    }

    @Schema(name = "FreightOriginResponse", description = "A warehouse in use and where its trucks leave from")
    public record Origin(UUID warehouseId, String warehouseCode, String warehouseName,
                         @Schema(nullable = true) String address, @Schema(nullable = true) BigDecimal latitude,
                         @Schema(nullable = true) BigDecimal longitude, @Schema(nullable = true) String geoSource,
                         @Schema(nullable = true) Long version, @Schema(nullable = true) Instant updatedAt,
                         @Schema(nullable = true) String updatedByName) {
    }

    /**
     * Pricing round 2 item 9: a warehouse's departure point set, before (null for a first set, the only kind now) and
     * after.
     */
    public record OriginChange(UUID warehouseId, @Schema(nullable = true) String addressBefore,
                               @Schema(nullable = true) BigDecimal latitudeBefore,
                               @Schema(nullable = true) BigDecimal longitudeBefore,
                               @Schema(nullable = true) String addressAfter, BigDecimal latitudeAfter,
                               BigDecimal longitudeAfter, UUID changedBy, @Schema(nullable = true) String changedByName,
                               Instant changedAt) {
    }
}
