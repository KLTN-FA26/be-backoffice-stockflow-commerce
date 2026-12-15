package com.stockflow.order.internal.controller.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What "Báo giá lại" answers (B3.1; THIET-KE k.4): the new draft as {@code GET /quotes/{id}} shows it, the pricing
 * requests it waits for, and the lines priced at what was agreed last time that are now below their floor. No cost,
 * no margin: Sales read it.
 *
 * @param replayed true when the request id had drawn the draft already (nothing was opened this time)
 */
public record RequoteResponse(QuoteResponse quote, List<OpenedCostRequest> openedCostRequests,
                              List<BelowFloorLine> belowFloorLines, boolean replayed) {

    /** A pricing request of a SKU of the draft: the carton counts still to price, its due time and status. */
    public record OpenedCostRequest(UUID id, String sku, List<Integer> cartons, Instant dueAt, String status) {
    }

    /** A line kept at last time's price, now below its floor (prices of one piece, VND). */
    public record BelowFloorLine(int lineNo, String sku, int cartons, BigDecimal unitPrice, BigDecimal floorUnitPrice,
                                 BigDecimal suggestedUnitPrice) {
    }
}
