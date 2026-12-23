package com.stockflow.inventory.api;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * The cartons production orders brought, where the order module cannot see them: received, and so no longer awaited
 * from the workshop, but still standing in a receiving area, and so held for no order.
 */
public interface ProductionCartons {

    /**
     * Per production order and SKU, the cartons of its lots received and not put away yet ({@code INBOUND}); a
     * production order or a SKU with none is left out.
     */
    Map<UUID, Map<String, Integer>> awaitingPutaway(Collection<UUID> productionOrderIds);
}
