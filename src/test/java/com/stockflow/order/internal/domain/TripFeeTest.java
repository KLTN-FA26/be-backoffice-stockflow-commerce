package com.stockflow.order.internal.domain;

import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.OrderShipmentStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static com.stockflow.order.internal.domain.DeliveryFailureCase.FeeState.CHARGED;
import static com.stockflow.order.internal.domain.DeliveryFailureCase.FeeState.DROPPED;
import static com.stockflow.order.internal.domain.DeliveryFailureCase.FeeState.PENDING;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * WF-05 redelivery review round 3: the one rule a redelivery fee follows, fact by fact - a decision or a withdrawal on
 * the follow-up case never settles it; its closure for good does.
 */
class TripFeeTest {

    private static DeliveryFailureCase.FeeState decide(OrderShipmentStatus trip, DeliveryFailureReason reason,
                                                       TripFee.FollowUp followUp, boolean orderClosed) {
        return TripFee.decide(new TripFee.Facts(trip, reason, followUp, orderClosed));
    }

    private static TripFee.FollowUp followUp(DeliveryFailureCase.Status status, DeliveryFailureReason cause) {
        return new TripFee.FollowUp(status, cause);
    }

    @Test
    @DisplayName("delivered: charged - also after a correction back to DELIVERED")
    void deliveredCharges() {
        assertThat(decide(OrderShipmentStatus.DELIVERED, null, null, false)).isEqualTo(CHARGED);
        assertThat(decide(OrderShipmentStatus.DELIVERED, DeliveryFailureReason.OTHER, null, true)).isEqualTo(CHARGED);
        // P5 (15 BR-35): a redelivery delivered with exceptions is charged as one delivered.
        assertThat(decide(OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS, null, null, false)).isEqualTo(CHARGED);
    }

    @Test
    @DisplayName("with the carrier: pending")
    void inTransitWaits() {
        assertThat(decide(OrderShipmentStatus.HANDED_OVER, null, null, false)).isEqualTo(PENDING);
    }

    @Test
    @DisplayName("LOST or DAMAGED: dropped, whatever Sales record")
    void theCarriersLossDrops() {
        assertThat(decide(OrderShipmentStatus.RETURNED, DeliveryFailureReason.DAMAGED,
                followUp(DeliveryFailureCase.Status.CANCELLED, DeliveryFailureReason.REFUSED), false)).isEqualTo(DROPPED);
        assertThat(decide(OrderShipmentStatus.DELIVERY_FAILED, DeliveryFailureReason.LOST, null, false))
                .isEqualTo(DROPPED);
    }

    @Test
    @DisplayName("R3-1: a decision not carried out settles nothing; the follow-up case closed for good does, by its cause")
    void onlyAFinalCauseSettles() {
        assertThat(decide(OrderShipmentStatus.RETURNED, DeliveryFailureReason.CUSTOMER_ABSENT,
                followUp(DeliveryFailureCase.Status.REDELIVERY, DeliveryFailureReason.OTHER), false)).isEqualTo(PENDING);
        assertThat(decide(OrderShipmentStatus.RETURNED, DeliveryFailureReason.CUSTOMER_ABSENT,
                followUp(DeliveryFailureCase.Status.OPEN, null), false)).isEqualTo(PENDING);
        assertThat(decide(OrderShipmentStatus.RETURNED, DeliveryFailureReason.CUSTOMER_ABSENT,
                followUp(DeliveryFailureCase.Status.REDELIVERED, DeliveryFailureReason.REFUSED), false))
                .isEqualTo(CHARGED);
        assertThat(decide(OrderShipmentStatus.RETURNED, DeliveryFailureReason.CUSTOMER_ABSENT,
                followUp(DeliveryFailureCase.Status.CANCELLED, DeliveryFailureReason.OTHER), true)).isEqualTo(DROPPED);
        assertThat(decide(OrderShipmentStatus.RETURNED, DeliveryFailureReason.OTHER,
                followUp(DeliveryFailureCase.Status.CANCELLED, DeliveryFailureReason.WRONG_ADDRESS), true))
                .as("Sales' cause over the recorded reason").isEqualTo(CHARGED);
    }

    @Test
    @DisplayName("a follow-up closed by the system (settled as the carrier's): dropped")
    void aSystemClosureDrops() {
        assertThat(decide(OrderShipmentStatus.RETURNED, DeliveryFailureReason.REFUSED,
                followUp(DeliveryFailureCase.Status.CANCELLED, null), true)).isEqualTo(DROPPED);
    }

    @Test
    @DisplayName("the order closed or taken by a claim while it waits: dropped, never pending for ever")
    void aClosedOrderDrops() {
        assertThat(decide(OrderShipmentStatus.RETURNED, DeliveryFailureReason.REFUSED, null, true)).isEqualTo(DROPPED);
        assertThat(decide(OrderShipmentStatus.DELIVERY_FAILED, DeliveryFailureReason.CUSTOMER_ABSENT, null, true))
                .isEqualTo(DROPPED);
    }

    @Test
    @DisplayName("R3-2: a failure the customer's waits for Sales' cause; one that is not drops until that cause comes")
    void aFailureWaitsOrDrops() {
        assertThat(decide(OrderShipmentStatus.DELIVERY_FAILED, DeliveryFailureReason.REFUSED, null, false))
                .isEqualTo(PENDING);
        assertThat(decide(OrderShipmentStatus.DELIVERY_FAILED, DeliveryFailureReason.OTHER, null, false))
                .isEqualTo(DROPPED);
    }
}
