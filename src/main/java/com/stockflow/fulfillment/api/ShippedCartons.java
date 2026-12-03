package com.stockflow.fulfillment.api;

import java.util.List;
import java.util.UUID;

/**
 * A shipment and the cartons it carried (team plan 4D-2).
 *
 * @param status        the shipment's status (kltn-docs 09 §5): {@code RETURNED} once the carrier brought it back (RTO)
 * @param failureReason why its delivery failed ({@code CUSTOMER_ABSENT}, {@code REFUSED}, {@code WRONG_ADDRESS},
 *                      {@code LOST}, {@code DAMAGED}, {@code OTHER}); null when none was recorded
 * @param cartons       by LPN
 */
public record ShippedCartons(UUID shipmentId, String code, UUID orderId, UUID warehouseId, String status,
                             String failureReason, List<ShippedCarton> cartons) {

    public ShippedCartons {
        cartons = List.copyOf(cartons);
    }

    /** A shipment whose failure reason is not asked for. */
    public ShippedCartons(UUID shipmentId, String code, UUID orderId, UUID warehouseId, String status,
                          List<ShippedCarton> cartons) {
        this(shipmentId, code, orderId, warehouseId, status, null, cartons);
    }

    /**
     * Whether its goods, brought back, go to the dispatch areas they left from rather than into quarantine (WF-05,
     * team decision 2026-12-02): a carrier's return for a reason Sales decide - any but the carrier's own LOST and
     * DAMAGED, or none recorded (kltn-docs 09 §4.3 step 3). Quarantine is kept for goods that are faulty.
     */
    public boolean returnsToDispatchOrigin() {
        return !"LOST".equals(failureReason) && !"DAMAGED".equals(failureReason);
    }

    /** Whether the carrier brought it back to the warehouse (09 §5: DELIVERY_FAILED → RETURNED). */
    public boolean returned() {
        return "RETURNED".equals(status);
    }
}
