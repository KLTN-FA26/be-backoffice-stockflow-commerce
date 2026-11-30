package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A redelivery fee suggestion (WF-05 redelivery spec §3.9; D58 (4)): what the system suggests Sales charge for
 * delivering again the goods of a delivery failure case - a figure shown beside the fee field, never copied into it.
 */
@Schema(name = "RedeliveryFeeSuggestion")
public record RedeliveryFeeSuggestionResponse(
        @Schema(description = "Send back as feeSuggestionId with the decision") UUID suggestionId,
        UUID caseId,
        @Schema(allowableValues = {"OWN_TRIP", "WITH_NEXT_BATCH"}) String mode,
        @Schema(nullable = true) UUID travelsWithBatchId,
        @Schema(nullable = true) Integer travelsWithBatchSeq,
        @Schema(description = "VND before VAT, whole; null when nothing could be priced (see notPricedBecause). For "
                + "WITH_NEXT_BATCH: what the returned goods add to the next batch's trip, never below 0",
                nullable = true) BigDecimal amount,
        @Schema(example = "VND", nullable = true) String currency,
        @Schema(description = "Where it came from. Parse tolerantly: a live carrier quote may be added",
                example = "VEHICLE_RENTAL_ESTIMATE") String source,
        @Schema(description = "Why amount is null: NO_PRICED_VEHICLE (no complete option with a reference rental "
                + "price), TIMED_OUT (the planner did not answer in time), NOTHING_ESTIMABLE (no returned carton can be "
                + "measured). Parse tolerantly", nullable = true) String notPricedBecause,
        @Schema(description = "The trip with the returned goods (and, for WITH_NEXT_BATCH, the next batch's cartons "
                + "too); its first option is the one priced") Estimate withReturnedGoods,
        @Schema(description = "WITH_NEXT_BATCH: the next batch's trip alone", nullable = true) Estimate nextBatchAlone,
        @Schema(description = "SKUs whose carton could not be measured, left out: UNKNOWN_SKU, NO_CARTON, "
                + "NO_CARTON_SIZE") List<QuoteShippingEstimateResponses.Missing> missing,
        Instant computedAt,
        @Schema(nullable = true) String computedByName) {

    /** The cartons of one estimate and the vehicle options it answered, cheapest complete priced first. */
    public record Estimate(long cartons, BigDecimal volumeM3, BigDecimal weightKg,
                           List<QuoteShippingEstimateResponses.VehicleOption> options) {
    }
}
