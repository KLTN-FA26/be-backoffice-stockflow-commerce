package com.stockflow.order.internal.domain;

import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.OrderShipmentStatus;

/**
 * WF-05 redelivery review round 3 (owner, D58 (1), (4); 17 §4.15 step 65): the one rule deciding where a redelivery
 * fee above 0 stands, from the facts of the trip that carried the goods again - nothing else. Re-evaluated whenever a
 * fact changes (the trip's outcome reported or corrected, its return received, its follow-up case closed, the order
 * closed), so a fee charged and later undone, or dropped and later due, follows them.
 *
 * <ul>
 *   <li>The trip was delivered: CHARGED.</li>
 *   <li>It is still with the carrier: PENDING.</li>
 *   <li>It failed LOST or DAMAGED: DROPPED - the carrier's.</li>
 *   <li>It failed, and the case of its goods (the follow-up case) is closed for good - terminated with the cause Sales
 *       found, or its goods handed over again: CHARGED for a cause of the customer's, DROPPED otherwise; closed by the
 *       system (settled as the carrier's): DROPPED. A decision not carried out yet (OPEN, REDELIVERY) settles nothing.</li>
 *   <li>The order can no longer wait for that decision - its rest closed, a customer's claim owns it: DROPPED.</li>
 *   <li>Otherwise PENDING while the reason the trip failed on is the customer's word, DROPPED when it is not (a
 *       correction to a failure that is not the customer's) - both owe nothing, and the follow-up case's final cause
 *       still decides.</li>
 * </ul>
 */
public final class TripFee {

    private TripFee() {
    }

    /**
     * @param tripStatus  the redelivery shipment's status now
     * @param tripReason  why it failed, as recorded (the carrier's report or a correction); null when it did not
     * @param followUp    the case opened for the goods of that trip; null when none
     * @param orderClosed the order can no longer wait for a decision on that trip: its rest closed, a claim owns it
     */
    public record Facts(OrderShipmentStatus tripStatus, DeliveryFailureReason tripReason, FollowUp followUp,
                        boolean orderClosed) {
    }

    /**
     * @param status      the follow-up case's status
     * @param cause       the cause Sales recorded on it; null when none (yet, or closed by the system)
     */
    public record FollowUp(DeliveryFailureCase.Status status, DeliveryFailureReason cause) {
    }

    public static DeliveryFailureCase.FeeState decide(Facts facts) {
        if (facts.tripStatus() == OrderShipmentStatus.DELIVERED
                || facts.tripStatus() == OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS) {
            // P5: a redelivery delivered with exceptions is charged as one delivered - 15 BR-35 makes the fee
            // independent of how the redelivery went (P7 rewrites this path).
            return DeliveryFailureCase.FeeState.CHARGED;
        }
        if (facts.tripStatus() == OrderShipmentStatus.HANDED_OVER) {
            return DeliveryFailureCase.FeeState.PENDING;
        }
        DeliveryFailureReason reason = facts.tripReason();
        if (reason == DeliveryFailureReason.LOST || reason == DeliveryFailureReason.DAMAGED) {
            return DeliveryFailureCase.FeeState.DROPPED;
        }
        FollowUp followUp = facts.followUp();
        if (followUp != null && (followUp.status() == DeliveryFailureCase.Status.CANCELLED
                || followUp.status() == DeliveryFailureCase.Status.REDELIVERED)) {
            return followUp.cause() != null && followUp.cause().customerAttributable()
                    ? DeliveryFailureCase.FeeState.CHARGED : DeliveryFailureCase.FeeState.DROPPED;
        }
        if (facts.orderClosed()) {
            return DeliveryFailureCase.FeeState.DROPPED;
        }
        return reason == null || reason.customerAttributable() ? DeliveryFailureCase.FeeState.PENDING
                : DeliveryFailureCase.FeeState.DROPPED;
    }
}
