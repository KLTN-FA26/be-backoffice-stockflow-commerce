package com.stockflow.fulfillment.api;

import java.time.Instant;
import java.util.UUID;

/**
 * The goods of a failed shipment were received back on a return receipt (P7a; kltn-docs 03 §4.2 step 12, 09 §5:
 * DELIVERY_FAILED → RETURNED). Since Part 7 the receipt is what says the goods are back - the warehouse manager no
 * longer records "RETURNED" by hand - so the receipt's confirmation moves the shipment, and the order with it, in its
 * own transaction: a shipment is never RETURNED while no receipt took its goods, nor a receipt confirmed while its
 * shipment still reads failed.
 *
 * <p>Only the receiving module calls it, after checking the shipment is one its receipt is against; the person is the
 * receipt's confirmer, who needs no delivery-outcome permission - receiving goods back is their job.</p>
 */
public interface ShipmentReturns {

    /**
     * Moves a DELIVERY_FAILED shipment to RETURNED and tells the order, under the shipment's row lock then the order's.
     * A shipment RETURNED already is left as it is (a later trip of the same goods, WF-05 Q-11).
     *
     * @throws com.stockflow.common.error.BusinessException {@code SHIPMENT_NOT_FOUND}; {@code SHIPMENT_STATE_CONFLICT}
     *         for a shipment that is neither failed nor returned
     */
    void returnedToWarehouse(UUID shipmentId, UUID by, Instant at);
}
