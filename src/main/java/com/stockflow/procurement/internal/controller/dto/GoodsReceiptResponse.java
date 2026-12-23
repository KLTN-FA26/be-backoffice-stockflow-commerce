package com.stockflow.procurement.internal.controller.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A goods receipt with its lines. {@code quantityForPutaway} per line: what it puts away, every unit it received
 * (there is no quality check at the warehouse, kltn-docs 03 BR-07).
 *
 * <p>4A-5: {@code receiptType} is {@code PRODUCTION} - the receipt names its production order
 * ({@code productionOrderId}, {@code productionOrderCode} - also the lot of every line - its
 * {@code productionOrderStatus}), and each line names its
 * {@code productionOrderLineId} and carries {@code production}, the line against what it orders.</p>
 */
public record GoodsReceiptResponse(UUID id, String number, UUID warehouseId, String warehouseCode,
                                   String warehouseName, String status, String deliveryNote, String note,
                                   Instant receivedAt, UUID receivedBy, String receivedByName, Instant confirmedAt,
                                   UUID confirmedBy, String confirmedByName, Instant closedAt, List<Line> lines,
                                   String receiptType, UUID productionOrderId,
                                   String productionOrderCode, String productionOrderStatus,
                                   @io.swagger.v3.oas.annotations.media.Schema(description = "The lines the "
                                           + "production coordinator handed over with this receipt: the most the "
                                           + "warehouse counts of each. Empty on one started without a handover")
                                   List<HandoverLine> handover,
                                   @io.swagger.v3.oas.annotations.media.Schema(description = "The workshop of the "
                                           + "receipt's warehouse that printed the goods")
                                   UUID workshopId, String workshopCode, String workshopName) {

    /** A line handed over, and what this receipt counts of it so far. */
    public record HandoverLine(UUID productionOrderLineId, String sku, int handedOverCartons, int countedCartons) {
    }

    /**
     * No expiry: there is none (03 BR-06, team plan 5-1). {@code unitOfMeasure}: the packing unit of
     * the line's cartons, null for a historical line counted loose. {@code looseQuantity}: the part counted into no
     * carton (the line less the {@code nominalQty} of each carton counted in). {@code packages}: the line's cartons by LPN,
     * voided ones left out (SCRUM-473). {@code units}: the carton the line is received in - the one its order line was
     * signed in (Q7, Q10), even retired - for the counting screen's unit picker.
     */
    public record Line(UUID id, UUID inventoryItemId, String sku, int quantity, String lotNumber,
                       String locationCode, String note,
                       int quantityForPutaway, String unitOfMeasure, int looseQuantity,
                       List<Package> packages, List<Unit> units,
                       @io.swagger.v3.oas.annotations.media.Schema(description = "4A-5: the production order line a"
                               + " production receipt's line counts")
                       UUID productionOrderLineId,
                       @io.swagger.v3.oas.annotations.media.Schema(description = "4A-5: the line against its"
                               + " production order line")
                       ProductionLineProgress production) {
    }

    /**
     * 4A-5 (kltn-docs 03 §3 output, §4.1 step 3): a production line in cartons of {@code unitsPerCarton} and in units.
     * {@code ordered*}: what the production order line orders. {@code received*}: what confirmed receipts counted in
     * so far, this one included once confirmed. {@code thisReceipt*}: this receipt's. {@code remaining*}: what stays
     * open once this receipt is counted in - for a draft, ordered less received less this receipt.
     */
    public record ProductionLineProgress(int unitsPerCarton, int orderedCartons, int receivedCartons,
                                         int thisReceiptCartons, int remainingCartons, int orderedUnits,
                                         int receivedUnits, int thisReceiptUnits, int remainingUnits) {
    }

    /**
     * A packing unit of the line's item, by code: cartons are counted in the {@code active} one; {@code factor} is the
     * pieces one carton of it holds.
     */
    public record Unit(String unitOfMeasure, int factor, boolean active) {
        /** Constant false, kept for the FE: the base unit has no row and is no longer listed (V20261226000200). */
        @Deprecated
        @JsonProperty("base")
        public boolean base() {
            return false;
        }

        /**
         * Constant false, kept for the FE until FE issue 220; removed with the gated Task 6. The default purchase unit
         * is gone; it was {@code true} for the base unit only.
         */
        @Deprecated
        @JsonProperty("defaultPurchase")
        public boolean defaultPurchase() {
            return false;
        }
    }

    /**
     * One labelled carton. {@code quantity}: what is in it now - what was counted into it while RECEIVING, what is
     * left in it once in stock; {@code countedAt}: when it was counted in, null until then - a counted carton holds {@code nominalQty};
     * {@code nominalQty}: what its unit holds; {@code status}: RECEIVING, IN_STOCK, CONSUMED or LOST;
     * {@code locationCode}: where it stands now - the receiving area, then wherever it was moved or put away.
     */
    public record Package(UUID id, String lpn, int quantity, Instant countedAt, int nominalQty, String status,
                          String locationCode) {
    }
}
