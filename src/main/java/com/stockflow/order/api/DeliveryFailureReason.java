package com.stockflow.order.api;

/**
 * Why the carrier could not deliver (kltn-docs 09 §4.3 step 2 and edge cases): the customer was absent, refused it,
 * the address was wrong, the parcel was lost or arrived damaged, or something else the note explains.
 *
 * <p>Two questions are asked of a reason, and they are kept apart on purpose (WF-05 redelivery spec r2, owner
 * 2026-12-01). {@link #waitsForSalesDecision()} is asked of the shipment's recorded reason at its return receipt and
 * chooses the path: only the carrier's own failures settle at once. {@link #customerAttributable()} is asked of the
 * cause Sales record when they decide - what really happened, as agreed with the customer - and says whether the
 * customer answers for the failed trip. The carrier's word picks the path; it never decides money.</p>
 */
public enum DeliveryFailureReason {
    CUSTOMER_ABSENT,
    REFUSED,
    WRONG_ADDRESS,
    /** 09 §4.3 step 5 (P5): the vehicle broke down or could not reach the address - the seller's, never the customer's. */
    VEHICLE_ISSUE,
    LOST,
    DAMAGED,
    OTHER;

    /**
     * Whether goods brought back for this reason wait for Sales' decision once their return receipt is confirmed -
     * every reason but {@link #LOST} and {@link #DAMAGED}, which are the carrier's and settle at once (Q-7, Q-19).
     * OTHER waits too: a load-level report records OTHER, and Sales find out what happened before anything is closed.
     * A shipment recorded before reasons existed has none; callers test {@code reason == null ||
     * reason.waitsForSalesDecision()}.
     */
    public boolean waitsForSalesDecision() {
        return this != LOST && this != DAMAGED;
    }

    /**
     * Whether this cause is the customer's doing - absent, refused, or a wrong address given. Asked of the cause Sales
     * decided ({@code DeliveryFailureCase.decidedCause}), never of the carrier's report: it is what may make the
     * customer answer for a failed trip.
     */
    public boolean customerAttributable() {
        return this == CUSTOMER_ABSENT || this == REFUSED || this == WRONG_ADDRESS;
    }
}
