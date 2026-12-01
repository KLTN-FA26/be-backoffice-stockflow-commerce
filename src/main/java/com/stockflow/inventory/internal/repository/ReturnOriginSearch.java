package com.stockflow.inventory.internal.repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Which return receipt a carton came back into quarantine on (WF-05, kltn-docs 20 §4.4, 05 §4.4), read from the
 * ledger by the carton itself - never by its SKU, the newest order or a date guess.
 *
 * <p>A confirmed return receipt writes one {@code RECEIPT} line per carton it stocked, {@code reference_type =
 * 'GOODS_RECEIPT'}, {@code reference_id} the receipt, {@code order_id} / {@code order_number} the customer order
 * ({@code CartonReturnService.receive}; {@code uk_stock_movement_return_receipt}). A carton's <i>stay</i> in
 * quarantine begins with the latest line that took it into QUARANTINE - that receipt line, or a line that brought it
 * from another status (a hand quarantine, a damaged put-back); a move between quarantine areas begins none. The stay
 * came from a return exactly when that line is a return receipt's. A {@code QUARANTINE_RELEASE} putaway task opens
 * during a stay and its putaway line ({@code PUTAWAY_TASK}, the task's id) ends it, so the task's stay is the one
 * begun at or before that line - or before now while the task is open. A carton is in one stay at a time, so it
 * belongs to one receipt, and one order, at a time.</p>
 */
public interface ReturnOriginSearch {

    /** The ledger line a stay in quarantine began with, when it is a return receipt's. */
    record ReturnEntry(UUID returnReceiptId, UUID orderId, String orderNumber, Instant enteredAt) {
    }

    /**
     * A carton in stock in quarantine now whose stay began on a return receipt.
     *
     * @param returnOwnership  {@code PENDING} while its return request's refund is undecided (WF-05 Q-4); null on a
     *                         carrier's return
     * @param writeOffPending  a write-off of it awaits approval
     */
    record QuarantinedReturn(UUID stockPackageId, String lpn, String sku, String lotNumber, int quantity,
                             String locationCode, String returnOwnership, boolean writeOffPending,
                             ReturnEntry entry) {
    }

    /** The return receipt the carton's current stay in quarantine began on; empty when it is not in one. */
    Optional<ReturnEntry> currentReturnOf(UUID stockPackageId);

    /**
     * For each putaway task (by id, with its carton's LPN), the return receipt of the stay it releases the carton
     * from; a task whose stay did not begin on a return receipt is absent.
     */
    Map<UUID, ReturnEntry> ofPutawayTasks(Map<UUID, String> lpnByTask);

    /**
     * Every carton in stock in quarantine whose current stay began on a return receipt, oldest stay first; within
     * {@code warehousePrefixes} (the caller's warehouses; null when not limited) and {@code warehousePrefix} (one
     * warehouse; null for any).
     */
    List<QuarantinedReturn> quarantinedReturns(Collection<String> warehousePrefixes, String warehousePrefix);
}
