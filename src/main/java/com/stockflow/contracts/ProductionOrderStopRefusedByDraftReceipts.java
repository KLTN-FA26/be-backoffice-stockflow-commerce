package com.stockflow.contracts;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Published by the <b>order</b> module when a production order could not be cancelled or closed because goods receipts
 * against it are still drafts (4A-5; owner decision UNH-DRAFT-RCPT, 29/11): the warehouse that receives it is told to cancel
 * (or confirm) the drafts, after which the person presses the button again. The refusal itself stays. Published in its own
 * transaction, so the notice survives the refused request's rollback; delivered at least once.
 *
 * <p>Facts only: the production order's code and the receipt numbers.</p>
 *
 * @param productionOrderId     the production order
 * @param code                  its code, for the notice's words
 * @param action                {@code cancelled} or {@code closed}: what was refused
 * @param receiptNumbers        the draft receipts' numbers, never empty
 * @param receivingWarehouseId  the warehouse that receives it, whose staff are told; may be null
 * @param occurredAt            when it was refused
 */
public record ProductionOrderStopRefusedByDraftReceipts(UUID productionOrderId, String code, String action,
                                                         List<String> receiptNumbers, UUID receivingWarehouseId,
                                                         Instant occurredAt) {

    public ProductionOrderStopRefusedByDraftReceipts {
        receiptNumbers = receiptNumbers == null ? List.of() : List.copyOf(receiptNumbers);
    }
}
