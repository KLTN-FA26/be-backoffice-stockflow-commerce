package com.stockflow.reporting.internal.controller.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * One stock ledger line behind a row of the stock summary (role screens R-1): the row's drill-down. {@code column} is
 * the summary column it counts into - RECEIVED, RETURNED, PUT_BACK, PICKED, ADJUSTED_IN, ADJUSTED_OUT, OTHER_IN or
 * OTHER_OUT - and {@code units} what it counts there, positive in every column: summed per column, the lines of a row
 * are that row's columns. A move inside the warehouse counts into none and is not a line here.
 *
 * <p>Not {@code reporting.internal.domain.StockSummaryLine}, the summary's row: this is the wire shape of a ledger
 * line, named as the API contract names it.</p>
 *
 * @param lpn         the carton the line moved
 * @param orderId     the order the line was for (a pick, a put-back), as the ledger recorded it
 * @param orderNumber that order's number, as the ledger recorded it
 */
public record StockSummaryLine(UUID movementId, Instant occurredAt, String column, String movementType, String lpn,
                               int units, String fromLocation, String toLocation, String referenceType,
                               UUID referenceId, UUID orderId, String orderNumber) {
}
