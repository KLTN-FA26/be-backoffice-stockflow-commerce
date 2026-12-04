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

    @Schema(description = "What was kept when a revision was sent. method VEHICLES (sent before the budget): the sent "
            + "lines' figures and the vehicles Sales asked for on exactly those lines and batches, else null. method "
            + "BUDGET: the budget estimate the revision was sent with, the fee sent, each line's surcharge, and the "
            + "difference from the budget (VC-2, shown, never refused)")
    public record QuoteShippingSnapshot(int revision, int plannedDeliveryBatches, QuoteShippingTotals totals,
                                        List<VehicleOption> whole, List<VehicleOption> perBatch, Instant sentAt,
                                        String sentByName, String method, String status, String notPricedReason,
                                        String routeKind, BigDecimal contingencyPercent, BigDecimal estimatedCost,
                                        BigDecimal budget, List<BudgetBatch> batches, List<BudgetLine> lines,
                                        BigDecimal shippingFee, List<SentSurcharge> surcharges, BigDecimal difference,
                                        BigDecimal differencePercent) {
    }

    @Schema(description = "SE3 / Q4: the quote's latest on-demand vehicle estimate (or null), its sent snapshots, "
            + "newest first, and its latest budget estimate (or null)")
    public record QuoteShippingEstimates(QuoteShippingVehicles latestOnDemand, List<QuoteShippingSnapshot> sent,
                                         QuoteShippingBudgetResponse latestBudget) {
    }

    @Schema(description = "Q3: the cartons, m³ and kg of the lines that can be measured, and the lines left out")
    public record BudgetTotals(long cartons, BigDecimal volumeM3, BigDecimal weightKg, List<Missing> missing) {
    }

    @Schema(description = "The vehicle type chosen for a batch and how many")
    public record ChosenVehicle(UUID vehicleTypeId, String code, String name, int vehicles,
                                int lastVehicleFillPercent) {
    }

    @Schema(description = "One delivery batch priced (VC-5, VC-10): status PRICED or NOT_PRICED (notPricedReason "
            + "TIMED_OUT, NO_PRICED_VEHICLE, TOO_MANY_CARTONS, NO_VEHICLE_TYPE, TOO_MANY_COMPOSITIONS, "
            + "NOTHING_ESTIMABLE); priceSource RENTAL_PRICE (an "
            + "estimate stored before 2026-12-02 may read AHAMOVE_ESTIMATE; no carrier field is returned any more). "
            + "Prices are of one vehicle, VND; costExclVat = vehicles x unitPriceExclVat")
    public record BudgetBatch(int batchNo, int cartons, BigDecimal volumeM3, BigDecimal weightKg, String status,
                              String notPricedReason, ChosenVehicle chosen, List<VehicleOption> options,
                              String priceSource, BigDecimal unitPriceExclVat, BigDecimal costExclVat) {
    }

    @Schema(description = "One line's share of the budget by volume (VC-3): budgetPerCarton (4 dp) and the suggested "
            + "surcharge per carton (whole VND, rounded up); null for a line that cannot be measured (missingReason) or "
            + "when nothing was priced")
    public record BudgetLine(String sku, int cartons, List<Integer> batchCartons, BigDecimal cartonVolumeM3,
                             BigDecimal volumeM3, boolean estimable, String missingReason, BigDecimal budgetShare,
                             BigDecimal budgetPerCarton,
                             @Schema(description = "Pricing round 2 item 4: the distance fee shared by volume, whole "
                                     + "VND per carton, rounded up - what Sales may type as the line's shipping "
                                     + "surcharge; null when the distance fee was not priced")
                             BigDecimal suggestedSurchargePerCarton,
                             @Schema(description = "The vehicle budget shared by volume, whole VND per carton, rounded "
                                     + "up: a staff figure for the profit and loss, never the suggestion")
                             BigDecimal budgetSurchargePerCarton) {
    }

    @Schema(description = "One line's surcharge as it was sent (VC-2)")
    public record SentSurcharge(String sku, int cartons, BigDecimal surchargePerCarton, BigDecimal lineFee) {
    }

    @Schema(description = "Q3: the shipping budget of an offer (VC-4) - sum over the batches of vehicles x price excl. "
            + "VAT, plus the contingency in force - with each line's share and suggestion. status NOT_PRICED (with "
            + "notPricedReason) still answers 200: Sales type the surcharges and may send. routeKind INTRA_PROVINCE, "
            + "INTER_PROVINCE, PROVINCE_ONLY (no address yet) or UNKNOWN (an address: since 2026-12-02 no carrier "
            + "pickup point tells whether the route stays within one province). suggestedFee sums the lines that have a suggestion. estimateId null when no quote was named. "
            + "Staff only, never shown to the customer")
    public record QuoteShippingBudgetResponse(UUID estimateId, UUID quoteId, Instant computedAt, String computedByName,
                                              UUID originWarehouseId, String deliveryProvinceCode, String routeKind,
                                              BigDecimal contingencyPercent, String status, String notPricedReason,
                                              BudgetTotals totals, List<BudgetBatch> batches,
                                              BigDecimal estimatedCost, BigDecimal budget, List<BudgetLine> lines,
                                              BigDecimal suggestedFee, BigDecimal suggestedDifference,
                                              String fingerprint, DistanceShippingFee distanceShippingFee) {
    }

    /**
     * Pricing plan 2026-12-03 section 2 (formula 2.1): the shipping fee by distance band x m3 the quote suggests, beside
     * the vehicle budget above. Null on an estimate made before the policy existed.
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
