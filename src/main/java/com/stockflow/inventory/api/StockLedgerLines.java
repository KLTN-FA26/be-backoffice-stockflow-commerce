package com.stockflow.inventory.api;

import com.stockflow.common.api.PageResponse;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * The ledger lines behind one row of the stock summary (role screens R-1): every line of a SKU that changed a warehouse
 * over a period, each in the column of the summary it counts into. Summed per column, the lines are that row's
 * columns - the classification is {@link StockLedgerTotals}' own, written once for both reads, so the drill-down
 * cannot drift from the totals. A move inside the warehouse (putaway, carton moves, a pick to the staging area, a
 * status change) counts into no column and is not listed, as the totals leave it out.
 *
 * <p>Its own interface rather than more of {@link InventoryService}: a read for one report.</p>
 */
public interface StockLedgerLines {

    /** The summary's columns; an "in" column is a line that brought the units into the warehouse, "out" took them. */
    enum Column {
        /** A production order's goods received ({@code RECEIPT} of a {@code GOODS_RECEIPT_LINE}). */
        RECEIVED,
        /** A return receipt's cartons ({@code RECEIPT} of a {@code GOODS_RECEIPT}, 4D-2). */
        RETURNED,
        /** A picked carton booked back into stock ({@code PUT_BACK} from no location). */
        PUT_BACK,
        /** Picked out for an order ({@code PICK}). */
        PICKED,
        /** An approved adjustment or a count correction up. */
        ADJUSTED_IN,
        /** An approved adjustment or a count correction down. */
        ADJUSTED_OUT,
        /** Any other line into the warehouse: the movement types of removed flows, an opening line. */
        OTHER_IN,
        /** Any other line out of the warehouse. */
        OTHER_OUT
    }

    /**
     * One ledger line as the warehouse saw it.
     *
     * @param units       the units of the carton the line names (its standard count; the ledger keeps no quantity,
     *                    ADR-0011), positive in every column, an out column included - as the summary counts it
     * @param orderId     the order the line was for (a pick, a put-back), as the ledger recorded it; null otherwise
     * @param orderNumber that order's number as the ledger recorded it
     */
    record Line(UUID movementId, Instant occurredAt, Column column, String movementType, String lpn, int units,
                String fromLocation, String toLocation, String referenceType, UUID referenceId, UUID orderId,
                String orderNumber) { }

    /**
     * The lines of {@code sku} that changed {@code warehouseId} from 00:00 of {@code from} to 00:00 of the day after
     * {@code to}, business days in Asia/Ho_Chi_Minh as the totals count them; oldest first.
     *
     * @throws com.stockflow.common.error.BusinessException {@code OUT_OF_DATA_SCOPE} for a warehouse the caller is not
     *         assigned to; {@code WAREHOUSE_NOT_FOUND}; {@code VALIDATION_FAILED} for a missing warehouse, SKU or day,
     *         or a period that starts after it ends; {@code UNSUPPORTED_PARAMETER} for a bad page or size
     */
    PageResponse<Line> lines(UUID warehouseId, String sku, LocalDate from, LocalDate to, int page, int size);
}
