package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The floor and suggested price of each break Sales are typing (B2.3; KE-HOACH 3.6), per carton as Sales type it. No
 * cost, margin or percent: Sales never read them (BR-Q10).
 */
public final class PriceCheckResponses {

    private PriceCheckResponses() {
    }

    @Schema(name = "PriceCheckTierResponse")
    public record TierResponse(
            @Schema(description = "The line's position in the request, from 1") int lineNo,
            String sku,
            @Schema(description = "Where the break starts, in cartons") int cartons,
            @Schema(description = "The lowest carton price sent without the Sales Manager; null without a cost",
                    nullable = true)
            BigDecimal floorCartonPrice,
            @Schema(description = "The carton price the margin policy suggests; null without a cost", nullable = true)
            BigDecimal suggestedCartonPrice,
            @Schema(description = "The last day of the cost the prices are read from", nullable = true)
            LocalDate costValidUntil,
            @Schema(allowableValues = {"AT_OR_ABOVE_SUGGESTED", "DISCRETION", "BELOW_FLOOR", "NO_COST",
                    "COST_EXPIRED", "BELOW_LOWEST_BREAK", "NOT_PRICED"}) String verdict) {
    }

    /**
     * @param needsApproval a break is below its floor: sending waits for the Sales Manager
     * @param ready         every break has a cost to price it from: sending is not refused for it
     */
    @Schema(name = "PriceCheckResponse", description = "Per break: the floor, the suggested price and the verdict")
    public record Response(UUID customerId, boolean needsApproval, boolean ready, List<TierResponse> tiers) {
    }
}
