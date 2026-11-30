package com.stockflow.order.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.EnumSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WF-05 redelivery spec r2: the two questions asked of a reason - which path a return takes at its receipt, and whether
 * a cause Sales found is the customer's - each defined once.
 */
class DeliveryFailureReasonTest {

    @Test
    @DisplayName("the customer's three: absent, refused, wrong address")
    void customerAttributableIsTheCustomersThree() {
        assertThat(Arrays.stream(DeliveryFailureReason.values()).filter(DeliveryFailureReason::customerAttributable))
                .containsExactlyInAnyOrder(DeliveryFailureReason.CUSTOMER_ABSENT, DeliveryFailureReason.REFUSED,
                        DeliveryFailureReason.WRONG_ADDRESS);
    }

    @Test
    @DisplayName("everything but LOST and DAMAGED waits for Sales, OTHER included")
    void everythingButLostAndDamagedWaitsForSales() {
        assertThat(Arrays.stream(DeliveryFailureReason.values()).filter(r -> !r.waitsForSalesDecision()))
                .containsExactlyInAnyOrder(DeliveryFailureReason.LOST, DeliveryFailureReason.DAMAGED);
        assertThat(EnumSet.complementOf(EnumSet.of(DeliveryFailureReason.LOST, DeliveryFailureReason.DAMAGED)))
                .allMatch(DeliveryFailureReason::waitsForSalesDecision);
    }
}
