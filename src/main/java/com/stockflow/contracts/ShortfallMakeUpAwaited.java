package com.stockflow.contracts;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A make-up delivery lacks cartons and the system did not draw up the production order for all of them (owner
 * 22/12/2026): its warehouse has several workshops in use, or none, or its one workshop does not print a SKU -
 * or a carton of it was lost since, which only they may have made again. The
 * Production Coordinator says which workshop prints what; notification tells them after the commit.
 *
 * @param skus the SKUs no production order was drawn up for
 */
public record ShortfallMakeUpAwaited(UUID eventId, UUID orderId, String orderNumber, UUID cardId, String cardCode,
                                     UUID warehouseId, List<String> skus, Instant awaitedAt) {
}
