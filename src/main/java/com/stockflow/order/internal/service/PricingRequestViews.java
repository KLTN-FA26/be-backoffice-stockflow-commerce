package com.stockflow.order.internal.service;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * What the pricing request screens answer (HOP-DONG-API §1-§4, the contract both front ends were coded against): field
 * names are the contract's. No view Sales read carries a cost: costs are only in {@link Costs}, behind
 * {@code sales-cost-sheets:READ}. No view names a warehouse chosen for a request: none is (owner 20/12).
 */
public final class PricingRequestViews {

    private PricingRequestViews() {
    }

    // ---- shared shapes (§1) -----------------------------------------------------------------------------------------

    @Schema(name = "PricingDeliveryAddress")
    public record DeliveryAddress(UUID addressId, String recipientName, String phone, String line1, String line2,
                                  String wardCode, String wardName, String provinceCode, String provinceName,
                                  String countryCode, String label) {
    }

    @Schema(name = "PricingUserRef")
    public record UserRef(UUID id, String name) {
    }

    @Schema(name = "PricingWarehouseRef")
    public record WarehouseRef(UUID id, String code, String name, String address) {
    }

    // ---- the request (§2) -------------------------------------------------------------------------------------------

    @Schema(name = "PricingRequestRow")
    public record Row(UUID id, String requestNumber, int revisionNo, String status, String source, UUID customerId,
                      String customerName, String customerCode, UUID projectId, String projectName, int lineCount,
                      int totalCartons, int batchCount, String deliveryLabel, UserRef confirmedBy,
                      Instant confirmedAt, Instant dueAt, boolean overdue,
                      LocalDate costValidUntil, boolean costsReused, UUID quoteId, String quoteNumber,
                      String quoteStatus, long version) {
    }

    @Schema(name = "PricingRequestResponse")
    public record Detail(UUID id, String requestNumber, int revisionNo, UUID rootId, UUID revisionOfId,
                         UUID supersededById, List<Revision> revisions, String status, String source,
                         UUID sourceQuoteRequestId, UUID requotedFromQuoteId, String requotedFromQuoteNumber,
                         UUID requotedFromOrderId, String requotedFromOrderNumber, UUID amendsOrderId,
                         String amendsOrderNumber, UUID customerId, String customerName, String customerCode,
                         UUID projectId, String projectName, int batchCount, LocalDate requestedDeliveryDate,
                         List<LocalDate> deliveryDates, DeliveryAddress deliveryAddress, String salesNote,
                         String belowMoqNote, List<Line> lines, List<Batch> batches, Feasibility feasibility,
                         UserRef confirmedBy, Instant confirmedAt, Instant routeDueAt, Instant costDueAt,
                         boolean overdue, Costed costed, Returned returned, Cancelled cancelled, QuoteRef quote,
                         List<String> actions, long version) {
    }

    public record Revision(UUID id, int revisionNo, String status, Instant confirmedAt) {
    }

    /** @param plates what the order means for the SKU's plates, worked out now; null when it cannot be said */
    @Schema(name = "PricingRequestLine")
    public record Line(UUID id, int lineNo, String sku, UUID customerSkuId, String productName, String variantName,
                       UUID designId, String designName, String previewUrl, int unitsPerCarton, int cartons,
                       long totalUnits, List<Integer> batchCartons, UUID amendsOrderLineId, PlateWork plates) {
    }

    @Schema(name = "PricingRequestBatch")
    public record Batch(int batchNo, int cartons, BigDecimal volumeM3, BigDecimal weightKg) {
    }

    /** The coordinator confirmed the delivery schedule can be met (owner 20/12): when, who, their note. */
    @Schema(name = "PricingFeasibility")
    public record Feasibility(Instant confirmedAt, UserRef confirmedBy, String note) {
    }

    public record Costed(Instant at, UserRef by, LocalDate validUntil, UUID reusedFromId, String reusedFromNumber) {
    }

    public record Returned(Instant at, UserRef by, String from, String reason) {
    }

    public record Cancelled(Instant at, UserRef by, String reason) {
    }

    public record QuoteRef(UUID id, String quoteNumber, String status, long version) {
    }

    @Schema(name = "PricingRequestDraft")
    public record Draft(String source, UUID customerId, String customerName, UUID projectId, String projectName,
                        UUID sourceQuoteRequestId, UUID requotedFromQuoteId, UUID requotedFromOrderId,
                        UUID amendsOrderId, int batchCount, LocalDate requestedDeliveryDate,
                        List<LocalDate> deliveryDates, UUID deliveryAddressId, List<DraftLine> lines,
                        String customerNote, List<String> warnings) {
    }

    public record DraftLine(String sku, UUID designId, String designName, String productName, int unitsPerCarton,
                            int cartons, List<Integer> batchCartons, Integer moq, UUID amendsOrderLineId) {
    }

    // ---- costing (§4) -----------------------------------------------------------------------------------------------

    /**
     * {@code warehouses}: every ACTIVE warehouse; {@link FactLine#warehouses}: those of them that print the line's
     * method. Fixed facts, the same for every customer asking the same (owner 20/12): the Accountant estimates freight
     * from them and decides the base cost; the system chooses none. {@code copyText} goes to a carrier, so it names only
     * the warehouses printing every line.
     */
    @Schema(name = "PricingCostingFacts")
    public record CostingFacts(UUID pricingRequestId, String requestNumber, String status, long version,
                               CustomerRef customer, DeliveryAddress deliveryAddress, int batchCount,
                               LocalDate requestedDeliveryDate, List<LocalDate> deliveryDates, List<Batch> batches,
                               String feasibilityNote, String belowMoqNote, List<WarehouseRef> warehouses,
                               List<FactLine> lines, Totals totals, String copyText) {
    }

    public record CustomerRef(UUID id, String code, String name) {
    }

    public record FactLine(UUID lineId, int lineNo, String sku, String productName, String variantName,
                           String material, String printMethodCode, String printMethodName, String layout,
                           String modelKind, Integer colourCount, List<Ink> inks, Integer plateCount,
                           FactPlateSet plateSet, List<WarehouseRef> warehouses, int unitsPerCarton, int cartons,
                           long totalUnits, Carton carton,
                           BigDecimal totalVolumeM3, BigDecimal totalWeightKg, List<Integer> batchCartons,
                           Files files) {
    }

    public record Ink(String hex, String name, String ref, boolean white, boolean spot, boolean special) {
    }

    public record FactPlateSet(UUID id, String status, boolean expired, String plateReuse, BigDecimal plateCost,
                               String feeState, WarehouseRef holder) {
    }

    public record Carton(BigDecimal lengthMm, BigDecimal widthMm, BigDecimal heightMm, BigDecimal weightKg,
                         BigDecimal volumeM3) {
    }

    public record Files(String printReadyUrl, String technicalSpecUrl) {
    }

    public record Totals(int cartons, long units, BigDecimal volumeM3, BigDecimal weightKg) {
    }

    @Schema(name = "PricingCostsResponse")
    public record Costs(UUID pricingRequestId, String status, long version, List<CostLine> lines,
                        RequestRef reusedFrom) {
    }

    public record CostLine(UUID lineId, String sku, UUID costSheetId, BigDecimal unitCost, LocalDate validFrom,
                           LocalDate validUntil, String origin, UserRef enteredBy, Instant enteredAt,
                           BigDecimal suggestedUnitPrice, BigDecimal floorUnitPrice, List<CostHistory> history) {
    }

    public record CostHistory(UUID costSheetId, BigDecimal unitCost, String origin, LocalDate validUntil,
                              String status) {
    }

    public record RequestRef(UUID id, String requestNumber) {
    }
}
