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
            + "NOTHING_ESTIMABLE); priceSource AHAMOVE_ESTIMATE or "
            + "RENTAL_PRICE; carrierPriceMissing why the carrier did not price it (NO_ADDRESS, NO_API_CARRIER, "
            + "NO_PICKUP_POINT, INTER_PROVINCE, NO_SERVICE_CODE, CARRIER_REFUSED, CARRIER_NO_ANSWER). Prices are of one "
            + "vehicle, VND; costExclVat = vehicles x unitPriceExclVat. carrierEnvironment PRODUCTION, STAGING or FAKE "
            + "(the fake Ahamove answered by its own formula) when the carrier priced it, else null: anything but "
            + "PRODUCTION is a test price")
    public record BudgetBatch(int batchNo, int cartons, BigDecimal volumeM3, BigDecimal weightKg, String status,
                              String notPricedReason, ChosenVehicle chosen, List<VehicleOption> options,
                              String priceSource, String carrierPriceMissing, String carrierCode,
                              String carrierEnvironment, String carrierRefusalCode, String serviceCode,
                              BigDecimal unitPriceInclVat,
                              BigDecimal unitVat, BigDecimal unitPriceExclVat, BigDecimal costExclVat) {
    }

    @Schema(description = "One line's share of the budget by volume (VC-3): budgetPerCarton (4 dp) and the suggested "
            + "surcharge per carton (whole VND, rounded up); null for a line that cannot be measured (missingReason) or "
            + "when nothing was priced")
    public record BudgetLine(String sku, int cartons, List<Integer> batchCartons, BigDecimal cartonVolumeM3,
                             BigDecimal volumeM3, boolean estimable, String missingReason, BigDecimal budgetShare,
                             BigDecimal budgetPerCarton, BigDecimal suggestedSurchargePerCarton) {
    }

    @Schema(description = "One line's surcharge as it was sent (VC-2)")
    public record SentSurcharge(String sku, int cartons, BigDecimal surchargePerCarton, BigDecimal lineFee) {
    }

    @Schema(description = "Q3: the shipping budget of an offer (VC-4) - sum over the batches of vehicles x price excl. "
            + "VAT, plus the contingency in force - with each line's share and suggestion. status NOT_PRICED (with "
            + "notPricedReason) still answers 200: Sales type the surcharges and may send. routeKind INTRA_PROVINCE, "
            + "INTER_PROVINCE, PROVINCE_ONLY or UNKNOWN (an address, but no API carrier pickup point at the origin "
            + "warehouse). suggestedFee sums the lines that have a suggestion. estimateId null when no quote was named. "
            + "Staff only, never shown to the customer")
    public record QuoteShippingBudgetResponse(UUID estimateId, UUID quoteId, Instant computedAt, String computedByName,
                                              UUID originWarehouseId, String deliveryProvinceCode, String routeKind,
                                              BigDecimal contingencyPercent, String status, String notPricedReason,
                                              BudgetTotals totals, List<BudgetBatch> batches,
                                              BigDecimal estimatedCost, BigDecimal budget, List<BudgetLine> lines,
                                              BigDecimal suggestedFee, BigDecimal suggestedDifference,
                                              String fingerprint) {
    }
}
