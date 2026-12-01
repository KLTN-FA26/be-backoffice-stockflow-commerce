package com.stockflow.procurement.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.procurement.internal.domain.GoodsReceiptStatus;
import com.stockflow.procurement.internal.domain.GoodsReceiptType;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Goods receipts against production orders (4A-5, kltn-docs 03 §4.1): {@link #createForProductionOrder}, then
 * {@link #replaceLines}, {@link #confirm} or {@link #cancel} - whole cartons of each production order line's standard
 * count, the production order's code as the lot, nothing over what is ordered. There is no quality check at the
 * warehouse (kltn-docs 03 BR-07): a confirmed receipt goes straight to putaway.
 *
 * <p>Purchasing is gone (4A-8, kltn-docs 00 of 04/11): the receipts counted against a purchase order, or none, before
 * 4A-5 ({@link GoodsReceiptType#PURCHASE}) were deleted by {@code V20261214000100}; every receipt is against a
 * production order.</p>
 *
 * <p>Not on {@code procurement :: api}: nothing outside this module drives a receipt; other modules read receipts
 * through {@code GoodsReceiptQueries}. Other modules
 * learn about receipts from the {@code GoodsReceiptConfirmed} and {@code ReceiptStockReadyForPutaway}
 * events.</p>
 */
public interface GoodsReceipts {

    /** 4A-5: goods delivered by a producer against one production order (kltn-docs 03 §4.1 step 1). */
    record CreateForProductionOrder(UUID productionOrderId, String deliveryNote, String note) {
    }

    /**
     * One counted line of a production receipt (4A-5): its {@code productionOrderLineId}, the RECEIVING area its cartons
     * stand in, and its cartons in {@code packages} - at least one, each holding the line's standard count, which the
     * system assigns: no count of pieces is given (03 §3, BR-13), and a carton of another count is not listed. The
     * line's pieces are its cartons times that count. There is no lot to give: the lot is the production order's code (BR-03), and one
     * given is refused on its field; nor an expiry date, which nothing records (01 BR-17, 03 BR-06; team plan 5-1).
     * {@code unitOfMeasure} is optional: when given it must be the SKU's carton, its one active packing unit (01 BR-03),
     * which must hold that count; {@code sku}, when given, must be the production order line's.
     */
    record NewLine(UUID productionOrderLineId, String lotNumber, String locationCode, String note, String unitOfMeasure, List<NewPackage> packages, String sku) {

        public NewLine {
            packages = packages == null ? List.of() : List.copyOf(packages);
        }

        /** A line as a client usually sends it: its production order line, where its cartons are, the cartons. */
        public static NewLine ofProductionOrderLine(UUID productionOrderLineId, String locationCode,
                                                    List<NewPackage> packages) {
            return new NewLine(productionOrderLineId, null, locationCode, null, null, packages, null);
        }
    }

    /** One carton of a line, holding its standard count: {@code lpn} names one labelled before; null labels a new one. */
    record NewPackage(String lpn) {
    }

    /**
     * {@code quantityForPutaway}: what the line puts away, every unit it received. {@code unitOfMeasure}: the packing
     * unit of the line's cartons, null for a historical line counted loose. {@code looseQuantity}: what was counted
     * into no carton, {@code quantity} less the standard count of each carton counted in ({@code countedAt}) - none on a
     * production line. {@code packages}: the line's cartons, voided ones left out, by LPN - the client prints their
     * labels from these. {@code units}: the carton the line is received in - the one its order line was signed in
     * (Q7, Q10), even retired - so the counting screen can offer it without the product permission the unit
     * catalogue sits behind.
     */
    record LineView(UUID id, UUID inventoryItemId, String sku, int quantity, String lotNumber,
                    String locationCode, String note,
                    int quantityForPutaway, String unitOfMeasure, int looseQuantity,
                    List<PackageView> packages, List<UnitView> units, UUID productionOrderLineId,
                    ProductionLineProgress production) {
    }

    /**
     * 4A-5 (kltn-docs 03 §3 output, §4.1 step 3): a production receipt's line against its production order line, in
     * cartons and in units. {@code ordered}: what the line orders. {@code received}: what receipts confirmed so far
     * counted in - this one included once it is confirmed. {@code thisReceipt}: what this receipt counts.
     * {@code remaining}: what stays open once this receipt is counted in (for a draft: ordered less received less this
     * receipt; otherwise ordered less received). A short receipt leaves the rest open (BR-10).
     */
    record ProductionLineProgress(int unitsPerCarton, int orderedCartons, int receivedCartons, int thisReceiptCartons,
                                  int remainingCartons, int orderedUnits, int receivedUnits, int thisReceiptUnits,
                                  int remainingUnits) {
    }

    /**
     * A packing unit of the line's item, by code: cartons are counted in the {@code active} one; {@code factor} is the
     * pieces one of them holds.
     */
    record UnitView(String unitOfMeasure, int factor, boolean active) {
    }

    /**
     * One carton of a line. {@code quantity}: what is in it now - what was counted into it while RECEIVING, what is
     * left in it once in stock. {@code countedAt}: when it was counted in, null until then; a counted carton stands
     * for {@code nominalQty}, which the receipt's {@code looseQuantity} is reckoned from and which never changes once
     * the carton is in stock. {@code nominalQty}: what its unit holds. {@code status}: RECEIVING, IN_STOCK, CONSUMED or LOST. {@code locationCode}: where it
     * stands now, so a carton moved since it was received is found there.
     */
    record PackageView(UUID id, String lpn, int quantity, Instant countedAt, int nominalQty, String status,
                       String locationCode) {

        int countedUnits() {
            return countedAt == null ? 0 : nominalQty;
        }
    }

    /**
     * The names next to the ids are for display (SCRUM-464); a name is null when its row is gone. {@code productionOrder*},
     * {@code producer*}: the production order of a PRODUCTION receipt (4A-5).
     */
    record ReceiptView(UUID id, String number, UUID warehouseId, String warehouseCode, String warehouseName,
                       GoodsReceiptStatus status, String deliveryNote, String note, Instant receivedAt,
                       UUID receivedBy, String receivedByName, Instant confirmedAt, UUID confirmedBy,
                       String confirmedByName, Instant closedAt, List<LineView> lines,
                       GoodsReceiptType receiptType, UUID productionOrderId, String productionOrderCode,
                       String productionOrderStatus, UUID producerId, String producerName) {
    }

    /**
     * {@code receiptType}, {@code productionOrder*}, {@code producerName}: 4A-5. {@code cartons}: the cartons labelled on
     * it, voided ones left out (#526).
     */
    record Row(UUID id, String number, UUID warehouseId, String warehouseCode, String warehouseName,
               GoodsReceiptStatus status, String deliveryNote, Instant receivedAt, UUID receivedBy,
               String receivedByName, Instant confirmedAt, UUID confirmedBy, String confirmedByName,
               Instant closedAt, GoodsReceiptType receiptType, UUID productionOrderId, String productionOrderCode,
               String producerName, int cartons) {
    }

    /**
     * 4A-5 (kltn-docs 03 §4.1 step 1, BR-01, BR-15): a DRAFT receipt against one production order, at the warehouse it
     * is received at, while goods can be received against it; the production order registers the draft and is neither
     * cancelled nor closed while it is open. Its lines are its production order's lines, counted in whole cartons.
     *
     * @throws com.stockflow.common.error.BusinessException {@code PRODUCTION_ORDER_NOT_FOUND};
     *         {@code PRODUCTION_ORDER_NOT_RECEIVABLE}; 403 for a production order received at a warehouse the caller is
     *         not assigned to
     */
    ReceiptView createForProductionOrder(CreateForProductionOrder command, UUID userId);

    /**
     * Replace the whole count of a DRAFT production receipt, and label, recount or void each line's cartons to match it
     * (SCRUM-473).
     */
    ReceiptView replaceLines(UUID receiptId, List<NewLine> lines);

    /**
     * The count is final: the cartons are counted in as INBOUND stock at their receiving locations, the production
     * order moves on, and the receipt goes to putaway.
     */
    ReceiptView confirm(UUID receiptId, UUID userId);

    /**
     * A DRAFT only: nothing is counted in yet (BR-05); a posted receipt is corrected by an adjustment.
     */
    ReceiptView cancel(UUID receiptId);

    ReceiptView get(UUID receiptId);

    /** {@code productionOrderId}, {@code receiptType}: the receipts of one production order, of one type (4A-5). */
    PageResponse<Row> list(List<GoodsReceiptStatus> statuses, UUID warehouseId, String search, Instant receivedFrom,
                           Instant receivedTo, UUID productionOrderId, GoodsReceiptType receiptType, int page,
                           int size, String sort);
}
