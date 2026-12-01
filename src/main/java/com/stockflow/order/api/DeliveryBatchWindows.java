package com.stockflow.order.api;

import java.time.LocalDate;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * The window in force of delivery batches named by id: what tells the warehouse floor which pick task is due first
 * (the warehouse floor dashboard). A pick task carries its batch's id and nothing else of it. Read-only and unscoped,
 * as every read of another module is: the caller has already limited the tasks it asks about to its warehouses.
 */
public interface DeliveryBatchWindows {

    /**
     * @param seq         the batch's place in its delivery schedule, from 1
     * @param windowStart the first day of its delivery window in force
     * @param windowEnd   the last day of it: from the day after, the batch is late
     */
    record Window(UUID deliveryBatchId, int seq, LocalDate windowStart, LocalDate windowEnd) {
    }

    /** The windows of {@code deliveryBatchIds}, by id; an unknown id is left out. */
    Map<UUID, Window> of(Collection<UUID> deliveryBatchIds);
}
