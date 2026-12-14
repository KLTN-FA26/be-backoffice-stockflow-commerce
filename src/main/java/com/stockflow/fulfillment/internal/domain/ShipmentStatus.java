package com.stockflow.fulfillment.internal.domain;

/**
 * Lifecycle of a shipment (kltn-docs 09 §5.1). Mapped {@code EnumType.STRING}.
 *
 * <pre>
 *   READY_TO_DISPATCH ─handover + manifest─▶ HANDED_OVER ─▶ DELIVERED
 *          │                                      ├──────▶ DELIVERED_WITH_EXCEPTIONS (cartons refused or missing)
 *          │                                      └──────▶ DELIVERY_FAILED ─▶ DELIVERED (the manager's correction)
 *          └─order cancelled / parcels re-opened─▶ CANCELLED            └──▶ RETURNED (back through a receipt)
 * </pre>
 *
 * <p>The driver records one outcome per shipment, once (09 BR-50, q2 of P5: no redelivery on the spot). The warehouse
 * manager's correction (P6, 09 §5.1) is not a step of this table: it moves a result to any other result
 * ({@link #correctableTo}).</p>
 */
public enum ShipmentStatus {
    READY_TO_DISPATCH,
    HANDED_OVER,
    DELIVERED,
    DELIVERED_WITH_EXCEPTIONS,
    DELIVERY_FAILED,
    RETURNED,
    CANCELLED;

    /** The 09 §5 table, as one exhaustive switch. */
    public boolean canTransitionTo(ShipmentStatus target) {
        return switch (this) {
            case READY_TO_DISPATCH -> target == HANDED_OVER || target == CANCELLED;
            case HANDED_OVER -> target == DELIVERED || target == DELIVERED_WITH_EXCEPTIONS || target == DELIVERY_FAILED;
            case DELIVERY_FAILED -> target == DELIVERED || target == RETURNED;
            case DELIVERED, DELIVERED_WITH_EXCEPTIONS, RETURNED, CANCELLED -> false;
        };
    }

    /** A shipment whose goods count as shipped or on their way: not cancelled and not back at the warehouse. */
    public boolean isLive() {
        return this != CANCELLED && this != RETURNED;
    }

    /** Goods reached the customer: delivered, whole or with exceptions (09 §5.1). */
    public boolean delivered() {
        return this == DELIVERED || this == DELIVERED_WITH_EXCEPTIONS;
    }

    /** A delivery result the driver recorded: delivered, whole or with exceptions, or failed. */
    public boolean result() {
        return this == DELIVERED || this == DELIVERED_WITH_EXCEPTIONS || this == DELIVERY_FAILED;
    }

    /**
     * The warehouse manager's correction (09 §4.3 step 10, §5.1; P6): every direction between the three results, and a
     * delivery with exceptions to itself when its cartons change. Never from RETURNED - its goods are back - nor from a
     * shipment that has no result yet.
     */
    public boolean correctableTo(ShipmentStatus target) {
        return result() && target.result() && (this != target || target == DELIVERED_WITH_EXCEPTIONS);
    }
}
