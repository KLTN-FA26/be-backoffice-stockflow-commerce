package com.stockflow.order.internal.domain;

import com.stockflow.order.api.OrderStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static com.stockflow.order.api.OrderStatus.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * G3-2 (SCRUM-246): the order lifecycle, every pair of statuses. The expected table is written here a second time, by
 * hand, from kltn-docs 17 §5 and the G3-2 decisions, so a change to {@link OrderStatus#canTransitionTo} is a change
 * someone made on purpose in two places. 21 x 21 = 441 pairs, each allowed or refused.
 */
class OrderStatusTest {

    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED = Map.ofEntries(
            // 14 §5.3: a draft is placed only through its signed contract; checkout's edges went with it (4B-10).
            Map.entry(DRAFT, EnumSet.of(PENDING_CONTRACT, CANCELLED)),
            // 4B-5 (14 §5.3): signed - waiting for the installment on signing, confirmed, held for credit; back to
            // DRAFT when its contract is cancelled.
            Map.entry(PENDING_CONTRACT, EnumSet.of(DRAFT, PENDING_PAYMENT, CONFIRMED, ON_HOLD, CANCELLED)),
            Map.entry(PENDING_PAYMENT, EnumSet.of(CONFIRMED, CANCELLED)),
            // 4A-6 (17 §5.1): AWAITING_STOCK once a production order for its short next batch is sent.
            Map.entry(CONFIRMED, EnumSet.of(AWAITING_STOCK, IN_PRODUCTION, READY_TO_FULFILL, ON_HOLD, CANCELLED)),
            // 17 §5.1: released with every carton held; what it has handed over first; held; cancelled.
            Map.entry(AWAITING_STOCK, EnumSet.of(READY_TO_FULFILL, PARTIALLY_FULFILLED, ON_HOLD, CANCELLED)),
            // Legacy edges (IN_PRODUCTION is entered no more, V20261108000100); PARTIALLY_FULFILLED was PACK-EARLY.
            Map.entry(IN_PRODUCTION, EnumSet.of(READY_TO_FULFILL, PARTIALLY_FULFILLED, ON_HOLD, CANCELLED)),
            Map.entry(READY_TO_FULFILL, EnumSet.of(PICKING, PACKED, PARTIALLY_FULFILLED, ON_HOLD, CANCELLED)),
            Map.entry(PICKING, EnumSet.of(PACKED, PARTIALLY_FULFILLED, ON_HOLD, CANCELLED)),
            // PARTIALLY_REFUNDED: a shipment came back while the others arrived, its part refunded (RTM-RETURNED-PARTIAL).
            // CLOSED: the same with nothing made refundable (WF-05 BE-45, audit r2 contract M-6).
            // P9 (GT-34): no edge into DELIVERY_FAILED from anywhere - a failed delivery is no order status.
            Map.entry(PARTIALLY_FULFILLED, EnumSet.of(PACKED, SHIPPED, DELIVERED, RETURNED, ON_HOLD,
                    PARTIALLY_REFUNDED, CLOSED)),
            Map.entry(PACKED, EnumSet.of(SHIPPED, PARTIALLY_FULFILLED, ON_HOLD, CANCELLED)),
            Map.entry(ON_HOLD, EnumSet.of(CONFIRMED, PENDING_PAYMENT, AWAITING_STOCK, IN_PRODUCTION, READY_TO_FULFILL,
                    PICKING, PARTIALLY_FULFILLED, PACKED, CANCELLED)),
            // ON_HOLD: a shipment came back - held for the failed delivery (WF-05 fix plan, sections 2-3; legacy).
            // RETURNED (P9, 17 §5.1, GT-34): terminated with nothing delivered.
            Map.entry(SHIPPED, EnumSet.of(DELIVERED, PARTIALLY_FULFILLED, ON_HOLD, RETURNED)),
            // Legacy (P9): its edges out stay. SHIPPED (P6, 17 §5.1): a result corrected to a delivery with exceptions.
            Map.entry(DELIVERY_FAILED, EnumSet.of(DELIVERED, RETURNED, PARTIALLY_FULFILLED, ON_HOLD, SHIPPED)),
            Map.entry(DELIVERED, EnumSet.of(COMPLETED, RETURN_REQUESTED, SHIPPED)),
            // WF-05 BE-40: back to the status the claim was opened from; BE-46: where the shipments say.
            Map.entry(RETURN_REQUESTED, EnumSet.of(RETURNED, DELIVERED, COMPLETED, REFUNDED, PARTIALLY_REFUNDED,
                    SHIPPED, PARTIALLY_FULFILLED)),
            // WF-05 X-8 (BE-45): claims ended without a refund - back to the delivery path. CLOSED: the carrier brought
            // everything back or lost it and nothing was made refundable (audit r2 contract M-6).
            Map.entry(RETURNED, EnumSet.of(REFUNDED, PARTIALLY_REFUNDED, DELIVERED, COMPLETED, SHIPPED,
                    PARTIALLY_FULFILLED, CLOSED)),
            // RETURNED (TT-4): a refund record was voided - the order waits for its refund again.
            Map.entry(REFUNDED, EnumSet.of(CLOSED, RETURN_REQUESTED, RETURNED)),
            Map.entry(PARTIALLY_REFUNDED, EnumSet.of(CLOSED, RETURN_REQUESTED, RETURNED, PARTIALLY_FULFILLED)),
            Map.entry(COMPLETED, EnumSet.of(CLOSED, RETURN_REQUESTED)),
            Map.entry(CANCELLED, EnumSet.noneOf(OrderStatus.class)),
            Map.entry(CLOSED, EnumSet.noneOf(OrderStatus.class)));

    static Stream<Arguments> everyPair() {
        return Arrays.stream(values()).flatMap(from -> Arrays.stream(values()).map(to -> Arguments.of(from, to)));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("everyPair")
    @DisplayName("every pair of statuses is allowed exactly when the table says so")
    void everyTransition(OrderStatus from, OrderStatus to) {
        assertThat(from.canTransitionTo(to)).as("%s -> %s", from, to).isEqualTo(ALLOWED.get(from).contains(to));
    }

    @Test
    @DisplayName("the expected table names every status, and the retired IN_FULFILMENT / PAID are gone")
    void everyStatusIsInTheTable() {
        assertThat(ALLOWED.keySet()).containsExactlyInAnyOrder(values());
        assertThat(Arrays.stream(values()).map(Enum::name)).doesNotContain("IN_FULFILMENT", "PAID", "PAYMENT_FAILED");
        assertThat(OrderStatus.edges()).hasSize(ALLOWED.values().stream().mapToInt(Set::size).sum());
    }

    @Test
    @DisplayName("only CANCELLED and CLOSED are terminal; no status moves to itself")
    void terminalAndNoSelfLoops() {
        for (OrderStatus status : values()) {
            assertThat(status.isTerminal()).as(status.name()).isEqualTo(status == CANCELLED || status == CLOSED);
            assertThat(status.canTransitionTo(status)).as(status.name()).isFalse();
        }
    }

    @Test
    @DisplayName("cancellation stops at the first carton on a truck: PACKED may still be cancelled (LC-HUY), nothing after PARTIALLY_FULFILLED or SHIPPED (BR-031)")
    void cancellationStopsAtTheFirstPackage() {
        assertThat(EnumSet.allOf(OrderStatus.class).stream().filter(s -> s.canTransitionTo(CANCELLED)))
                .containsExactlyInAnyOrder(DRAFT, PENDING_CONTRACT, PENDING_PAYMENT, CONFIRMED, AWAITING_STOCK,
                        IN_PRODUCTION, READY_TO_FULFILL, PICKING, PACKED, ON_HOLD);
    }

    @Test
    @DisplayName("P9 (17 §5.1, GT-34): nothing moves into DELIVERY_FAILED; a legacy order still leaves it")
    void noOrderMovesIntoDeliveryFailed() {
        assertThat(EnumSet.allOf(OrderStatus.class).stream().filter(s -> s.canTransitionTo(DELIVERY_FAILED))).isEmpty();
        assertThat(EnumSet.allOf(OrderStatus.class).stream().filter(DELIVERY_FAILED::canTransitionTo))
                .containsExactlyInAnyOrder(DELIVERED, RETURNED, PARTIALLY_FULFILLED, ON_HOLD, SHIPPED);
    }

    @Test
    @DisplayName("a hold is entered from up to PACKED and the partly shipped state, and left back to each of them")
    void holdGoesBackWhereItCameFrom() {
        for (OrderStatus status : values()) {
            // PENDING_CONTRACT goes ON_HOLD only for credit, which a credit decision leaves; SHIPPED and
            // DELIVERY_FAILED only for a shipment that came back, which Sales' decision leaves (WF-05 fix plan).
            assertThat(status.mayBePutOnHold()).as(status.name()).isEqualTo(status.canTransitionTo(ON_HOLD)
                    && status != PENDING_CONTRACT && status != SHIPPED && status != DELIVERY_FAILED);
            if (status.mayBePutOnHold()) {
                assertThat(ON_HOLD.canTransitionTo(status)).as("ON_HOLD -> " + status).isTrue();
            }
        }
    }

    @Test
    @DisplayName("O-13: a draft is never placed without its contract - only PENDING_CONTRACT or CANCELLED (14 §5.3)")
    void aDraftIsPlacedOnlyThroughItsContract() {
        assertThat(EnumSet.allOf(OrderStatus.class).stream().filter(DRAFT::canTransitionTo))
                .containsExactlyInAnyOrder(PENDING_CONTRACT, CANCELLED);
        for (OrderStatus placed : EnumSet.of(PENDING_PAYMENT, CONFIRMED, ON_HOLD)) {
            assertThat(DRAFT.canTransitionTo(placed)).as("DRAFT -> " + placed).isFalse();
            assertThat(OrderStatus.edges()).doesNotContain("DRAFT>" + placed);
        }
    }

    @Test
    @DisplayName("stock is held from submission until the goods are handed over")
    void holdsStock() {
        assertThat(EnumSet.allOf(OrderStatus.class).stream().filter(OrderStatus::holdsStock))
                .containsExactlyInAnyOrder(PENDING_PAYMENT, CONFIRMED, AWAITING_STOCK, IN_PRODUCTION, READY_TO_FULFILL,
                        PICKING, PARTIALLY_FULFILLED, PACKED, ON_HOLD);
    }
}
