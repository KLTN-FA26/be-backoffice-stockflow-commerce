package com.stockflow.fulfillment.internal.domain;

/**
 * Why a shipment was not delivered (kltn-docs 09 §4.3 step 5): the customer was absent, refused the whole shipment,
 * the address was wrong, the vehicle could not get there, or something else the note explains.
 *
 * <p>{@link #LOST} and {@link #DAMAGED} are reasons of before (GT-1, GT-2, 10/12/2026): a missing or damaged carton is a
 * carton outcome and a transport incident now. Rows that carry them stay, read-only; a delivery is never recorded failed
 * with them again ({@link #retired()}). LATE was retired too (11/12/2026) but never existed in this schema.</p>
 */
public enum DeliveryFailureReason {
    CUSTOMER_ABSENT, REFUSED, WRONG_ADDRESS, VEHICLE_ISSUE, LOST, DAMAGED, OTHER;

    /** A reason of before: read, never recorded with a new delivery (09 §4.3 step 5). */
    public boolean retired() {
        return this == LOST || this == DAMAGED;
    }
}
