package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Answers of the Sales shipping estimate (HOP-DONG-API-2 SE1-SE3). Staff only, and labelled an estimate wherever it is
 * shown: the warehouse loads the real trucks and may combine orders. Nothing of it is ever part of the customer's quote.
 */
public final class QuoteShippingEstimateResponses {

    private QuoteShippingEstimateResponses() {
    }

    @Schema(description = "A line's figures; estimable=false when it was left out (see missing)")
    public record LineTotal(String sku, int cartons, BigDecimal volumeM3, BigDecimal weightKg, boolean estimable) {
    }

    @Schema(description = "A line left out: reason NO_CARTON (no single carton unit), NO_CARTON_SIZE (its carton lacks "
            + "a size or weight) or UNKNOWN_SKU")
    public record Missing(String sku, String reason) {
    }

    @Schema(description = "SE1: cartons, m³ (3 decimals) and kg (1 decimal) of the lines that can be measured. A stored "
            + "estimate (SE3) keeps the figures and what was missing, not each line's: its lines are empty")
    public record QuoteShippingTotals(long cartons, BigDecimal volumeM3, BigDecimal weightKg, List<LineTotal> lines,
                                      List<Missing> missing) {
    }

    @Schema(description = "One even batch's figures (each line's cartons over the batches, rounded up)")
    public record BatchTotals(int cartons, BigDecimal volumeM3, BigDecimal weightKg) {
    }

    @Schema(description = "How the cartons load on vehicles of one type (an estimate): lastVehicleFillPercent is the "
            + "larger of the last vehicle's volume and weight fill; rentalPrice the type's reference price of one "
            + "vehicle, VND, or null; budgetExhausted when the search ran out of its budget (with unplacedCartons 0 "
            + "still a complete option); timedOut when the type was not planned in time - nothing placed")
    public record VehicleOption(UUID vehicleTypeId, String code, String name, int vehicles, int lastVehicleFillPercent,
                                int unplacedCartons, BigDecimal rentalPrice, String currency,
                                boolean budgetExhausted, boolean timedOut) {
    }

    @Schema(description = "SE2: the vehicles of the whole quote and, with more than one planned batch, of one even "
            + "batch. estimateId null when nothing was stored (no quote yet, or cutOff). cutOff true when every option "
            + "of the whole quote, or of the even batch, timed out: the answer is returned but not kept as the quote's "
            + "estimate - ask again")
    public record QuoteShippingVehicles(UUID estimateId, UUID quoteId, int plannedDeliveryBatches,
                                        QuoteShippingTotals totals, List<VehicleOption> whole,
                                        List<VehicleOption> perBatch, BatchTotals perBatchTotals, Instant computedAt,
                                        String computedByName, boolean cutOff) {
    }

    @Schema(description = "What was kept when a revision was sent: the sent lines' figures, and the vehicles Sales "
            + "asked for on exactly those lines and batches, else null")
    public record QuoteShippingSnapshot(int revision, int plannedDeliveryBatches, QuoteShippingTotals totals,
                                        List<VehicleOption> whole, List<VehicleOption> perBatch, Instant sentAt,
                                        String sentByName) {
    }

    @Schema(description = "SE3: the quote's latest on-demand estimate (or null) and its sent snapshots, newest first")
    public record QuoteShippingEstimates(QuoteShippingVehicles latestOnDemand, List<QuoteShippingSnapshot> sent) {
    }
}
