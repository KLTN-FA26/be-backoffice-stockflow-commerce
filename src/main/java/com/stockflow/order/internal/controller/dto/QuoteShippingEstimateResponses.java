package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Answers of the Sales shipping estimate (HOP-DONG-API-2 SE1-SE3). Staff only, and labelled an estimate wherever it is
 * shown: the warehouse loads the real trucks and may combine orders. Nothing of it is ever part of the customer's quote.
 * The vehicle budget (its batches, vehicles, prices, contingency and difference from the fee) went on 2026-12-05 (owner
 * decision); the deprecated SE2 vehicle estimate is still answered.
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

    @Schema(description = "What was kept when a revision was sent. method VEHICLES (sent before the budget): the sent "
            + "lines' figures and the vehicles Sales asked for on exactly those lines and batches, else null. method "
            + "DISTANCE (or BUDGET, sent before 2026-12-05): the lines the revision was sent with, the fee sent and "
            + "each line's surcharge (VC-2)")
    public record QuoteShippingSnapshot(int revision, int plannedDeliveryBatches, QuoteShippingTotals totals,
                                        List<VehicleOption> whole, List<VehicleOption> perBatch, Instant sentAt,
                                        String sentByName,
                                        @Schema(allowableValues = {"VEHICLES", "BUDGET", "DISTANCE"}) String method,
                                        List<BudgetLine> lines, BigDecimal shippingFee,
                                        List<SentSurcharge> surcharges) {
    }

    @Schema(description = "SE3 / Q4: the quote's latest on-demand vehicle estimate (or null), its sent snapshots, "
            + "newest first, and its latest estimate a send can match (or null)")
    public record QuoteShippingEstimates(QuoteShippingVehicles latestOnDemand, List<QuoteShippingSnapshot> sent,
                                         QuoteShippingBudgetResponse latestBudget) {
    }

    @Schema(description = "Q3: the cartons, m³ and kg of the lines that can be measured, and the lines left out")
    public record BudgetTotals(long cartons, BigDecimal volumeM3, BigDecimal weightKg, List<Missing> missing) {
    }

    @Schema(description = "One carton line of the estimate: its cartons per batch, its m³, and the suggested surcharge "
            + "per carton; missingReason for a line that cannot be measured")
    public record BudgetLine(String sku, int cartons, List<Integer> batchCartons, BigDecimal cartonVolumeM3,
                             BigDecimal volumeM3, boolean estimable, String missingReason,
                             @Schema(description = "Pricing round 2 item 4: the distance fee shared by volume, whole "
                                     + "VND per carton, rounded up - what Sales may type as the line's shipping "
                                     + "surcharge; null when the distance fee was not priced")
                             BigDecimal suggestedSurchargePerCarton) {
    }

    @Schema(description = "One line's surcharge as it was sent (VC-2)")
    public record SentSurcharge(String sku, int cartons, BigDecimal surchargePerCarton, BigDecimal lineFee) {
    }

    @Schema(description = "Q3: the shipping estimate of an offer - each line's cartons per batch and m³, the fee by "
            + "distance band x m3 (distanceShippingFee) and each line's suggestion. suggestedFee sums the lines that "
            + "have a suggestion. fingerprint is what a send matches. estimateId null when no quote was named. Staff "
            + "only, never shown to the customer")
    public record QuoteShippingBudgetResponse(UUID estimateId, UUID quoteId, Instant computedAt, String computedByName,
                                              UUID originWarehouseId, String deliveryProvinceCode, BudgetTotals totals,
                                              List<BudgetLine> lines, BigDecimal suggestedFee, String fingerprint,
                                              DistanceShippingFee distanceShippingFee) {
    }

    /**
     * Pricing plan 2026-12-03 section 2 (formula 2.1): the shipping fee by distance band x m3 the quote suggests. Null on
     * an estimate made before the policy existed.
     *
     * @param status   ROAD, BAND_BY_HAND (priced), or why not: NO_ORIGIN, NO_DESTINATION, UNAVAILABLE (choose a band:
     *                 distanceBandCode), NOTHING_ESTIMABLE, INCOMPLETE (unmeasuredSkus)
     * @param fee      the sum of the batches' fees, whole VND excl. VAT; null when not priced
     * @param suggestedSurchargePerCarton per SKU: the fee shared by volume, rounded up per carton
     * @param unmeasuredSkus SKUs whose carton cannot be measured: status INCOMPLETE, nothing priced (item 5)
     * @param bands    the bands of the policy in force, for choosing one by hand (distanceBandCode) without the
     *                 settings permission (BO note 2026-12-03)
     */
    @Schema(description = "Pricing plan 2026-12-03 section 2: the shipping fee by distance band x m3. status ROAD, "
            + "BAND_BY_HAND, or not priced: NO_ORIGIN, NO_DESTINATION, UNAVAILABLE, NOTHING_ESTIMABLE, INCOMPLETE "
            + "(unmeasuredSkus)")
    public record DistanceShippingFee(UUID policyId, int policyVersionNo,
                                      @Schema(allowableValues = {"ROAD", "BAND_BY_HAND", "NO_ORIGIN",
                                              "NO_DESTINATION", "UNAVAILABLE", "NOTHING_ESTIMABLE", "INCOMPLETE"})
                                      String status, BigDecimal km,
                                      String bandCode, boolean bandChosenByHand, List<DistanceShippingFeeBatch> batches,
                                      BigDecimal fee, java.util.Map<String, BigDecimal> suggestedSurchargePerCarton,
                                      List<String> unmeasuredSkus, List<DistanceBand> bands) {
    }

    /**
     * One band of the policy in force: (fromKm, toKm], the first from 0, the last open (toKm null); pricePerExtraKm
     * on the open band only. A band with a per-km rate cannot be chosen by hand (it needs the km).
     */
    public record DistanceBand(String code, BigDecimal fromKm, @Schema(nullable = true) BigDecimal toKm,
                               BigDecimal dropFee, BigDecimal pricePerM3,
                               @Schema(nullable = true) BigDecimal pricePerExtraKm, boolean choosableByHand) {
    }

    /** One batch priced by distance: subtotal = dropFee + volumeFee + extraKmFee; fee after the minimum and rounding. */
    public record DistanceShippingFeeBatch(int batchNo, BigDecimal volumeM3, BigDecimal dropFee, BigDecimal volumeFee,
                                           BigDecimal extraKmFee, BigDecimal subtotal, boolean minimumApplied,
                                           BigDecimal fee) {
    }
}
