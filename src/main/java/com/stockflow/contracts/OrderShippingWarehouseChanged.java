package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by the <b>order</b> module when Sales change an order's shipping warehouse (kltn-docs 17 §4.2 step 2):
 * the order already had one and now has a different one. Choosing the first warehouse publishes nothing, nor does
 * choosing the one the order already has.
 *
 * <p>Fulfillment reads it: a load estimate was worked out for the trucks of one warehouse, so once the order ships from
 * another the estimate no longer answers for it and is superseded, rather than shown to the new warehouse's manager as
 * if it were theirs (role screens §C-W, W-3).</p>
 *
 * <p>All fields are set except {@code changedBy}, which is null when the system made the change.</p>
 *
 * See {@code package-info.java} for the rules on changing this contract.
 */
public record OrderShippingWarehouseChanged(
        UUID orderId,
        String orderNumber,
        UUID previousWarehouseId,
        UUID warehouseId,
        UUID changedBy,
        Instant changedAt
) {
}
