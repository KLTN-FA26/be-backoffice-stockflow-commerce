package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by the <b>procurement</b> module when the warehouse confirms a handover with fewer cartons than were handed
 * over, or cancels it (none counted), while the production order goes on: the cartons missing are to be made again. The <b>notification</b> module tells those who hand production goods
 * over. Once per receipt; consumers receive it in-process through {@code @ApplicationModuleListener}.
 *
 * @param handedOverCartons the cartons of every line handed over, a line the warehouse counted nothing of included
 * @param countedCartons    the cartons counted in
 */
public record ProductionHandoverCountedShort(UUID eventId, UUID receiptId, String receiptNumber,
                                             UUID productionOrderId, String productionOrderCode, UUID warehouseId,
                                             int handedOverCartons, int countedCartons, Instant at) {
}
