package com.stockflow.order.internal.service;

import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.HoldReason;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.ShipmentHandover;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderShipment;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.stockflow.order.internal.service.OrderFixtures.NOW;
import static com.stockflow.order.internal.service.OrderFixtures.STAFF;
import static com.stockflow.order.internal.service.OrderFixtures.codeOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WF-05 redelivery spec R1 (r2) on the order: goods brought back for a reason Sales decide - any but LOST and DAMAGED,
 * or none - have their units owed again at the receipt, not closed; every "nothing more is coming" rule stays false;
 * the reason is locked (G2); an order on a customer's return path settles as before (A2). P7c (owner 12/12/2026, 17
 * BR-42, GT-9): the receipt puts no hold on the order - it follows its shipments (PARTIALLY_FULFILLED, the units owed
 * again), its case alone holding later batches back; a hold of another reason in force stays as it is.
 */
class OrderAwaitDecisionTest {

    private static final UUID S1 = UUID.randomUUID();
    private static final UUID S2 = UUID.randomUUID();

    private static Instant day(int days) {
        return NOW.plus(Duration.ofDays(days));
    }

    /**
     * S1 (all cups) delivered, S2 (all lids) failed for {@code reason} and reported back: DELIVERY_FAILED while goods
     * of a reason Sales decide are on their way back (17 §4.15 step 62), PARTIALLY_FULFILLED otherwise.
     */
    private static Order partlyReturned(DeliveryFailureReason reason) {
        Order order = OrderFixtures.released();
        order.decidePartialShipment(true);
        order.startPicking(STAFF, NOW);
        order.markPacked(NOW, STAFF);
        order.recordHandover(new ShipmentHandover(S1, List.of(new ShipmentHandover.Line(order.lines().get(0).id(), 10)),
                NOW, STAFF));
        order.recordHandover(new ShipmentHandover(S2, List.of(new ShipmentHandover.Line(order.lines().get(1).id(), 5)),
                NOW, STAFF));
        order.recordShipmentDelivered(S1, day(1), STAFF);
        if (reason != null) {
            order.recordShipmentDeliveryFailed(S2, reason, reason == DeliveryFailureReason.OTHER ? "xe tải báo hoàn"
                    : null, day(1), STAFF);
            order.recordShipmentReturned(S2, day(2), STAFF);
        } else {
            // A shipment recorded back before failure reasons existed: RETURNED with none (historical rows only).
            order.restoreShipments(order.shipments().stream().map(s -> !s.id().equals(S2) ? s
                    : new OrderShipment(s.id(), s.quantities(), s.amount(), s.handedOverAt(), s.handedOverBy(),
                            com.stockflow.order.api.OrderShipmentStatus.RETURNED, day(2), STAFF, null, null,
                            s.carriage())).toList());
        }
        order.pullDomainEvents();
        order.pullTransitions();
        return order;
    }

    /** Only S2 (all lids) handed over and reported back for CUSTOMER_ABSENT: nothing delivered, cups still to ship. */
    private static Order onlyShipmentReturned() {
        Order order = OrderFixtures.released();
        order.decidePartialShipment(true);
        order.startPicking(STAFF, NOW);
        order.recordHandover(new ShipmentHandover(S2, List.of(new ShipmentHandover.Line(order.lines().get(1).id(), 5)),
                NOW, STAFF));
        order.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.CUSTOMER_ABSENT, null, day(1), STAFF);
        order.recordShipmentReturned(S2, day(2), STAFF);
        order.pullTransitions();
        return order;
    }

    private static OrderShipment shipment(Order order, UUID id) {
        return order.shipments().stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
    }

    @ParameterizedTest
    @EnumSource(value = DeliveryFailureReason.class, names = {"CUSTOMER_ABSENT", "REFUSED", "WRONG_ADDRESS", "OTHER"})
    @DisplayName("a waiting reason: units owed again, nothing closed, the order PARTIALLY_FULFILLED and not held (P7c), "
            + "no rule of 'nothing more is coming' true")
    void aWaitingReasonOwesTheUnitsAgain(DeliveryFailureReason reason) {
        Order order = partlyReturned(reason);
        assertThat(order.canAwaitDecision()).isTrue();

        Order.HoldForDecision hold = order.awaitDecisionOnReturn(S2, day(4), STAFF);

        assertThat(hold).isEqualTo(Order.HoldForDecision.NONE);
        OrderShipment s2 = shipment(order, S2);
        assertThat(s2.unitsClosedAt()).isEqualTo(day(4));
        assertThat(s2.closedGoodsValue()).as("nothing settled").isNull();
        assertThat(s2.owedAgain()).isTrue();
        assertThat(order.lines().get(1).cancelledQuantity()).as("not closed on the line").isZero();
        assertThat(order.outstandingUnits()).isEqualTo(5);
        assertThat(order.owesUnitsOf(S2)).isTrue();
        assertThat(order.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(order.holdReason()).isNull();
        assertThat(order.heldForDeliveryFailure()).isFalse();
        assertThat(order.deliveriesOver()).isFalse();
        assertThat(order.endedByCarrier()).isFalse();
        assertThat(order.deliveredInFullAt()).isEmpty();
        assertThat(order.pullTransitions()).as("from DELIVERY_FAILED, kept while the goods were on their way")
                .extracting(t -> t.to()).containsExactly(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(order.pullDomainEvents()).as("no ShipmentReturnSettled").noneMatch(e ->
                e instanceof com.stockflow.order.internal.domain.OrderEvent.ShipmentSettled);
    }

    @Test
    @DisplayName("a shipment recorded with no reason waits too")
    void noReasonWaits() {
        Order order = partlyReturned(null);
        assertThat(shipment(order, S2).failureReason()).isNull();

        Order.HoldForDecision hold = order.awaitDecisionOnReturn(S2, day(4), STAFF);

        assertThat(hold).isEqualTo(Order.HoldForDecision.NONE);
        assertThat(shipment(order, S2).owedAgain()).isTrue();
        assertThat(order.owesUnitsOf(S2)).isTrue();
        assertThat(order.heldForDeliveryFailure()).as("P7c: never held for it").isFalse();
        assertThat(order.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
    }

    @ParameterizedTest
    @EnumSource(value = DeliveryFailureReason.class, names = {"LOST", "DAMAGED"})
    @DisplayName("LOST and DAMAGED are the carrier's: they never wait (the receipt settles them)")
    void carrierReasonsNeverWait(DeliveryFailureReason reason) {
        Order order = partlyReturned(reason);

        assertThatThrownBy(() -> order.awaitDecisionOnReturn(S2, day(4), STAFF))
                .isInstanceOf(IllegalStateException.class);
        assertThat(order.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
    }

    @Test
    @DisplayName("nothing delivered: reported back, the order stays SHIPPED (not RETURNED; P9, GT-34 - DELIVERY_FAILED "
            + "before) while the goods are on their way; at the receipt PARTIALLY_FULFILLED, the units owed again, and "
            + "no hold (P7c)")
    void fromReturned() {
        Order whole = OrderFixtures.released();
        whole.startPicking(STAFF, NOW);
        whole.markPacked(NOW, STAFF);
        whole.recordHandover(new ShipmentHandover(S2, List.of(
                new ShipmentHandover.Line(whole.lines().get(0).id(), 10),
                new ShipmentHandover.Line(whole.lines().get(1).id(), 5)), NOW, STAFF));
        whole.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.REFUSED, null, day(1), STAFF);
        whole.recordShipmentReturned(S2, day(2), STAFF);
        assertThat(whole.status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(whole.awaitsDecisionFromReport(S2)).isTrue();
        assertThat(whole.returnAwaitingDecision()).as("G1: no later batch released from the report on").isTrue();
        whole.pullTransitions();

        whole.awaitDecisionOnReturn(S2, day(4), STAFF);

        assertThat(whole.pullTransitions()).extracting(t -> t.to())
                .containsExactly(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(whole.heldForDeliveryFailure()).isFalse();
        assertThat(whole.outstandingUnits()).isEqualTo(15);
        assertThat(whole.endedWithNothingDeliveredAt()).isEmpty();
        assertThat(whole.returnAwaitingDecision()).as("the case takes over from the receipt").isFalse();
    }

    @Test
    @DisplayName("review C1 / M1: Sales terminate while the goods are on their way back - their units leave the shipment "
            + "owed again, the order goes PARTIALLY_FULFILLED for the closure, and once the rest is closed nothing more "
            + "waits: the receipt only books the goods in")
    void terminatedBeforeTheReceipt() {
        Order order = partlyReturned(DeliveryFailureReason.REFUSED);
        assertThat(order.status()).as("P9 (GT-34): a failure leaves the order SHIPPED").isEqualTo(OrderStatus.SHIPPED);

        assertThat(order.releaseReturnsOnTheirWay(day(3), STAFF)).containsExactly(S2);

        OrderShipment s2 = shipment(order, S2);
        assertThat(s2.owedAgain()).isTrue();
        assertThat(s2.pathFixedAt()).isEqualTo(day(3));
        assertThat(s2.awaitsDecision()).isTrue();
        assertThat(order.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(order.returnAwaitingDecision()).isFalse();
        assertThat(order.releaseReturnsOnTheirWay(day(3), STAFF)).as("once").isEmpty();
    }

    @Test
    @DisplayName("review C1: once the rest was closed, a shipment that comes back later waits for nobody - no case at "
            + "the report, no hold at the receipt")
    void nothingWaitsAfterTheRestWasClosed() {
        Order order = partlyReturned(DeliveryFailureReason.REFUSED);
        order.releaseReturnsOnTheirWay(day(3), STAFF);
        order.closeRemainder(com.stockflow.order.api.CancellationReasonCode.DELIVERY_FAILED, "Khách huỷ phần còn lại",
                null, STAFF, day(3));

        assertThat(order.canAwaitDecision()).isFalse();
        assertThat(shipment(order, S2).awaitsDecision()).as("the termination ended it").isFalse();
        assertThat(shipment(order, S2).owedAgainEndedAt()).isEqualTo(day(3));
        assertThat(order.owesUnitsOf(S2)).isFalse();
    }

    @Test
    @DisplayName("P7c: an order on hold for another reason keeps that hold - nothing superseded, no status transition; "
            + "the units are owed again all the same")
    void anotherHoldStays() {
        Order order = onlyShipmentReturned();
        order.putOnHold(HoldReason.CUSTOMER, "chờ khách xác nhận", STAFF, day(3));
        order.pullTransitions();

        Order.HoldForDecision hold = order.awaitDecisionOnReturn(S2, day(4), STAFF);

        assertThat(hold).isEqualTo(Order.HoldForDecision.NONE);
        assertThat(order.status()).isEqualTo(OrderStatus.ON_HOLD);
        assertThat(order.holdReason()).isEqualTo(HoldReason.CUSTOMER);
        assertThat(order.statusBeforeHold()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(order.holdNote()).isEqualTo("chờ khách xác nhận");
        assertThat(shipment(order, S2).owedAgain()).isTrue();
        assertThat(order.pullTransitions()).isEmpty();
    }

    @Test
    @DisplayName("a second shipment back after the first was received: nothing raised, the order stays "
            + "PARTIALLY_FULFILLED and owes both")
    void aSecondShipmentBackRaisesNothing() {
        Order order = OrderFixtures.released();
        order.decidePartialShipment(true);
        order.startPicking(STAFF, NOW);
        order.markPacked(NOW, STAFF);
        order.recordHandover(new ShipmentHandover(S1, List.of(new ShipmentHandover.Line(order.lines().get(0).id(), 10)),
                NOW, STAFF));
        order.recordHandover(new ShipmentHandover(S2, List.of(new ShipmentHandover.Line(order.lines().get(1).id(), 5)),
                NOW, STAFF));
        order.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.REFUSED, null, day(1), STAFF);
        order.recordShipmentReturned(S2, day(2), STAFF);
        order.awaitDecisionOnReturn(S2, day(4), STAFF);
        // S1, still with the carrier when S2 was received, comes back too.
        order.recordShipmentDeliveryFailed(S1, DeliveryFailureReason.CUSTOMER_ABSENT, null, day(5), STAFF);
        order.recordShipmentReturned(S1, day(5), STAFF);
        order.pullTransitions();

        Order.HoldForDecision second = order.awaitDecisionOnReturn(S1, day(6), STAFF);

        assertThat(second).isEqualTo(Order.HoldForDecision.NONE);
        assertThat(order.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(order.holdReason()).isNull();
        assertThat(order.outstandingUnits()).isEqualTo(15);
        assertThat(order.pullTransitions()).isEmpty();
    }

    @Test
    @DisplayName("G2: the failure reason is locked once the receipt moved the units; a lost closure refuses the shipment "
            + "(G5); P7c: there is no hold to resolve")
    void guardsAfterTheReceipt() {
        Order order = partlyReturned(DeliveryFailureReason.CUSTOMER_ABSENT);
        order.awaitDecisionOnReturn(S2, day(4), STAFF);

        assertThat(codeOf(() -> order.correctShipmentFailureReason(S2, DeliveryFailureReason.DAMAGED, null)))
                .isEqualTo(ErrorCode.ORDER_SHIPMENT_INVALID_TRANSITION);
        assertThat(codeOf(() -> order.closeLostShipment(S2, "mất hàng", day(5), STAFF)))
                .isEqualTo(ErrorCode.ORDER_SHIPMENT_NOT_LOST_CLOSABLE);
        assertThat(codeOf(() -> order.resolveHold("gỡ", STAFF, day(5))))
                .isEqualTo(ErrorCode.ORDER_NOT_ON_HOLD);
        assertThat(shipment(order, S2).failureReason()).isEqualTo(DeliveryFailureReason.CUSTOMER_ABSENT);
    }

    @Test
    @DisplayName("G1: a shipment reported back for a waiting reason, its receipt pending, awaits a decision; LOST does not")
    void returnAwaitingDecision() {
        assertThat(partlyReturned(DeliveryFailureReason.REFUSED).returnAwaitingDecision()).isTrue();
        assertThat(partlyReturned(null).returnAwaitingDecision()).isTrue();
        assertThat(partlyReturned(DeliveryFailureReason.DAMAGED).returnAwaitingDecision()).isFalse();
        Order received = partlyReturned(DeliveryFailureReason.REFUSED);
        received.awaitDecisionOnReturn(S2, day(4), STAFF);
        assertThat(received.returnAwaitingDecision()).as("received: the case takes over").isFalse();
    }

    @Test
    @DisplayName("termination after waiting: no hold to lift (P7c), the rest closed - the returned units with the units "
            + "never shipped - and deliveries over")
    void terminationClosesTheOwedUnits() {
        Order order = partlyReturned(DeliveryFailureReason.REFUSED);
        order.awaitDecisionOnReturn(S2, day(4), STAFF);
        assertThat(order.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);

        order.closeRemainder(com.stockflow.order.api.CancellationReasonCode.DELIVERY_FAILED, "Khách huỷ", STAFF, day(6));

        assertThat(order.lines().get(1).cancelledQuantity()).isEqualTo(5);
        assertThat(order.outstandingUnits()).isZero();
        assertThat(order.deliveriesOver()).isTrue();
        assertThat(order.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(order.endedByCarrier()).as("on to the refund branch, as today").isTrue();
        assertThat(order.deliveredInFullAt()).contains(day(6));
    }

    @Test
    @DisplayName("A2: an order a customer's return holds (RETURN_REQUESTED) cannot wait; nor RETURNED with goods delivered")
    void aCustomersReturnPathCannotWait() {
        Order order = OrderFixtures.released();
        order.startPicking(STAFF, NOW);
        order.markPacked(NOW, STAFF);
        order.recordHandover(new ShipmentHandover(S1, List.of(
                new ShipmentHandover.Line(order.lines().get(0).id(), 10),
                new ShipmentHandover.Line(order.lines().get(1).id(), 5)), NOW, STAFF));
        order.recordShipmentDelivered(S1, day(1), STAFF);
        order.requestReturn(STAFF, day(2), "khách khiếu nại");
        assertThat(order.status()).isEqualTo(OrderStatus.RETURN_REQUESTED);

        assertThat(order.canAwaitDecision()).isFalse();
    }
}
