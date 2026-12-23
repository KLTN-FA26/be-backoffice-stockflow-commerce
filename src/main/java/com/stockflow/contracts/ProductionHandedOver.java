package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by the <b>procurement</b> module when the production coordinator hands finished cartons over to the
 * warehouse: a draft goods receipt waits there to be counted. The <b>notification</b> module tells those who receive
 * goods at that warehouse. Once per receipt; consumers receive it in-process through
 * {@code @ApplicationModuleListener}.
 *
 * @param cartons the cartons of every line handed over
 */
public record ProductionHandedOver(UUID eventId, UUID receiptId, String receiptNumber, UUID productionOrderId,
                                   String productionOrderCode, UUID warehouseId, int cartons, Instant at) {
}
