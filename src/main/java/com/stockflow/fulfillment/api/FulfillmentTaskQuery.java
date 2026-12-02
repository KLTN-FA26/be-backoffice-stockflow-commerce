package com.stockflow.fulfillment.api;

import java.util.UUID;

/**
 * Filters of the task list; every one is optional and they combine with AND. The caller's role and
 * warehouse assignments narrow the result further.
 *
 * @param status         a pick status name ({@code PENDING}, {@code PICKING}, ...); case-insensitive
 * @param warehouseId    only this warehouse's tasks; refused with OUT_OF_DATA_SCOPE for one the caller
 *                       is not assigned to
 * @param assignedUserId only this person's tasks
 * @param orderId        only the tasks of this order (an order may have several, one per delivery batch)
 * @param search         case-insensitive text found in the task number or the order number; blank means none
 */
public record FulfillmentTaskQuery(String status, UUID warehouseId, UUID assignedUserId, UUID orderId, String search,
                                   int page, int size) {

    /** The list without the order and text filters. */
    public FulfillmentTaskQuery(String status, UUID warehouseId, UUID assignedUserId, int page, int size) {
        this(status, warehouseId, assignedUserId, null, null, page, size);
    }
}
