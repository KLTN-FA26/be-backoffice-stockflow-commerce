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
     * Per SKU, the cartons of the lots of {@code productionOrderIds} received and not put away yet ({@code INBOUND});
     * a SKU with none is left out.
     */
    Map<String, Integer> awaitingPutaway(Collection<UUID> productionOrderIds);
}
