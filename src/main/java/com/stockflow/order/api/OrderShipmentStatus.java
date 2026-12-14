package com.stockflow.order.api;

/**
 * Where one shipment of an order stands, as far as the order is told (kltn-docs 09 §5 from the handover on): the
 * order learns of a shipment when it is handed over to the carrier, then of the outcome staff record.
 *
 * <pre>
 *   HANDED_OVER ─▶ DELIVERED
 *        └──────▶ DELIVERY_FAILED ─▶ DELIVERED (delivered on a retry) / RETURNED (back at the warehouse)
 * </pre>
 *
 * <p>The warehouse manager's correction (P6, 09 §5.1) moves a result to any other between DELIVERED,
 * DELIVERED_WITH_EXCEPTIONS and DELIVERY_FAILED ({@link #correctableTo}) - not a step of the lifecycle above.</p>
 */
public enum OrderShipmentStatus {
    HANDED_OVER,
    DELIVERED,
    /**
     * 09 §4.3 step 4 (P5): the customer took some cartons and refused or missed others. Delivered, not in full: the
     * order's status does not move (17 §5.1: it stays SHIPPED, never DELIVERED while the shortfall waits); only the warehouse manager's correction moves it
     * (P6).
     */
    DELIVERED_WITH_EXCEPTIONS,
    DELIVERY_FAILED,
    RETURNED;

    public boolean canTransitionTo(OrderShipmentStatus target) {
        return switch (this) {
            case HANDED_OVER -> target == DELIVERED || target == DELIVERED_WITH_EXCEPTIONS || target == DELIVERY_FAILED;
            case DELIVERY_FAILED -> target == DELIVERED || target == RETURNED;
            case DELIVERED, DELIVERED_WITH_EXCEPTIONS, RETURNED -> false;
        };
    }

    /**
     * Whether the warehouse manager's correction takes a shipment with this result to {@code target} (09 §5.1, P6):
     * every direction between DELIVERED, DELIVERED_WITH_EXCEPTIONS and DELIVERY_FAILED, and a delivery with exceptions
     * to itself (its cartons corrected).
     */
    public boolean correctableTo(OrderShipmentStatus target) {
        boolean result = this == DELIVERED || this == DELIVERED_WITH_EXCEPTIONS || this == DELIVERY_FAILED;
        boolean toResult = target == DELIVERED || target == DELIVERED_WITH_EXCEPTIONS || target == DELIVERY_FAILED;
        return result && toResult && (this != target || target == DELIVERED_WITH_EXCEPTIONS);
    }
}
