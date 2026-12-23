package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.ShipmentHandover;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * P7c on the aggregate (kltn-docs 17 §4.6 step 20, §4.16 step 74, BR-40, BR-41; TT-9): the missing cartons of a delivery
 * with exceptions settled by a reduction - owed to nobody, the order delivered once nothing else is missing - or by a
 * make-up delivery - owed again, carried by a make-up shipment and delivered by it; a reversal gives them back; a
 * correction never undoes what was settled. The order and its lines keep their counts.
 */
class OrderShortfallSettledTest {

    private static final Instant T0 = Instant.parse("2026-12-11T03:00:00Z");
    private static final UUID STAFF = UUID.randomUUID();
    private static final UUID S1 = UUID.randomUUID();
    private static final UUID S2 = UUID.randomUUID();
    private static final UUID MAKE_UP = UUID.randomUUID();
    private static final LocalDate DAY = LocalDate.of(2026, 12, 12);

    /** 10 cups on S1, delivered with 8 received; 5 lids on S2, delivered: SHIPPED, 2 cups missing. */
    private static Order shortOfTwoCups() {
        Order order = Order.draft(OrderNumber.of(LocalDate.of(2026, 12, 11), 9), UUID.randomUUID(), UUID.randomUUID(),
                List.of(Order.line(new Sku("CUP-12OZ"), 10, Money.vnd(100_000), null),
                        Order.line(new Sku("LID-90"), 5, Money.vnd(20_000), null)), T0);
        order.lines().forEach(line -> order.attachReservations(line.id(), List.of(UUID.randomUUID())));
        order.decidePartialShipment(true);
        order.sendContract(STAFF, T0);
        order.contractSigned(false, false, STAFF, T0);
        UUID warehouse = UUID.randomUUID();
        order.chooseShippingWarehouse(warehouse, true, STAFF, T0);
        order.release(warehouse, "HCM", STAFF, T0);
        order.startPicking(STAFF, T0);
        order.markPacked(T0, STAFF);
        order.recordHandover(new ShipmentHandover(S1, List.of(new ShipmentHandover.Line(cups(order), 10)), T0, STAFF));
        order.recordHandover(new ShipmentHandover(S2, List.of(new ShipmentHandover.Line(order.lines().get(1).id(), 5)),
                T0, STAFF));
        order.recordShipmentDeliveredWithExceptions(S1, 8, Map.of(cups(order), 8), DAY, day(1), STAFF);
        order.recordShipmentDelivered(S2, day(2), STAFF);
        order.pullDomainEvents();
        order.pullTransitions();
        return order;
    }

    private static UUID cups(Order order) {
        return order.lines().get(0).id();
    }

    private static Instant day(int days) {
        return T0.plus(Duration.ofDays(days));
    }

    private static OrderShipment shipment(Order order, UUID id) {
        return order.shipments().stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("BR-40: the shortfall open, the order is SHIPPED and not delivered in full")
    void openShortfallWaits() {
        Order order = shortOfTwoCups();
        assertThat(order.status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(shipment(order, S1).openShortfall(cups(order))).isEqualTo(2);
        assertThat(shipment(order, S1).shortfallOpen()).isTrue();
        assertThat(shipment(order, S1).deliveredUnits()).isEqualTo(8);
        assertThat(shipment(order, S1).receivedUnitsOf(cups(order))).isEqualTo(8);
        assertThat(order.deliveredInFullAt()).isEmpty();
    }

    @Test
    @DisplayName("17 §4.16 step 74: a reduction settles the missing cartons - the order is DELIVERED, delivered in full "
            + "as of the reduction (OrderDelivered once); its lines keep their counts")
    void reductionDelivers() {
        Order order = shortOfTwoCups();
        assertThat(order.reduceShortfall(S1, Map.of(cups(order), 2), day(3), STAFF)).isTrue();
        assertThat(order.status()).isEqualTo(OrderStatus.DELIVERED);
        assertThat(shipment(order, S1).reducedCartons()).containsEntry(cups(order), 2);
        assertThat(shipment(order, S1).deliveredSettled()).isTrue();
        assertThat(shipment(order, S1).deliveredUnits()).isEqualTo(10);
        assertThat(shipment(order, S1).receivedUnitsOf(cups(order))).as("the customer has eight").isEqualTo(8);
        assertThat(order.deliveriesOver()).isTrue();
        assertThat(order.deliveredInFullAt()).as("owner 12/12/2026: as of the reduction").contains(day(3));
        assertThat(shipment(order, S1).shortfallSettledAt()).isEqualTo(day(3));
        assertThat(order.pullDomainEvents()).filteredOn(OrderEvent.Delivered.class::isInstance).singleElement();
        assertThat(order.lines().get(0).quantity()).isEqualTo(10);
        assertThat(order.outstandingUnits()).isZero();
    }

    @Test
    @DisplayName("a reduction takes no more than is missing, and only off a delivery with exceptions")
    void reductionBounded() {
        Order order = shortOfTwoCups();
        Throwable tooMany = catchThrowable(() -> order.reduceShortfall(S1, Map.of(cups(order), 3), day(3), STAFF));
        assertThat(((BusinessException) tooMany).errorCode()).isEqualTo(ErrorCode.SHORTFALL_CARD_NOT_ACTIONABLE);
        Throwable delivered = catchThrowable(() -> order.reduceShortfall(S2, Map.of(order.lines().get(1).id(), 1),
                day(3), STAFF));
        assertThat(((BusinessException) delivered).errorCode()).isEqualTo(ErrorCode.ORDER_SHIPMENT_INVALID_TRANSITION);
        assertThat(order.status()).isEqualTo(OrderStatus.SHIPPED);
    }

    @Test
    @DisplayName("GT-43: a reduction is final - nothing gives its cartons back")
    void reductionIsFinal() {
        Order order = shortOfTwoCups();
        order.reduceShortfall(S1, Map.of(cups(order), 2), day(3), STAFF);
        assertThatThrownBy(() -> order.reduceShortfall(S1, Map.of(cups(order), -2), day(4), STAFF))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(order.status()).isEqualTo(OrderStatus.DELIVERED);
        assertThat(shipment(order, S1).reducedCartons()).containsEntry(cups(order), 2);
    }

    @Test
    @DisplayName("GT-43: a correction does not give back cartons reduced or made up - both are final")
    void correctionRefusedWhileSettled() {
        Order order = shortOfTwoCups();
        order.reduceShortfall(S1, Map.of(cups(order), 1), day(3), STAFF);
        Throwable toDelivered = catchThrowable(() -> order.correctShipmentToDelivered(S1, day(4), STAFF));
        assertThat(((BusinessException) toDelivered).errorCode()).isEqualTo(ErrorCode.SHORTFALL_REDUCTION_IN_PLACE);
        Throwable moreReceived = catchThrowable(() -> order.correctShipmentToExceptions(S1, 10, Map.of(cups(order), 10),
                DAY, day(4), STAFF));
        assertThat(((BusinessException) moreReceived).errorCode()).isEqualTo(ErrorCode.SHORTFALL_REDUCTION_IN_PLACE);
        // Fewer received is a further shortfall: the reduced carton stays, one more is open.
        order.correctShipmentToExceptions(S1, 7, Map.of(cups(order), 7), DAY, day(4), STAFF);
        assertThat(shipment(order, S1).openShortfall(cups(order))).isEqualTo(2);
        assertThat(shipment(order, S1).reducedCartons()).containsEntry(cups(order), 1);
    }

    @Test
    @DisplayName("GT-12, GT-20: a make-up owes the cartons again - PARTIALLY_FULFILLED; its shipment carries them and "
            + "delivers the order")
    void makeUpDelivers() {
        Order order = shortOfTwoCups();
        assertThat(order.makeUpShortfall(S1, Map.of(cups(order), 2), day(3), STAFF)).isTrue();
        assertThat(order.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(order.outstandingUnits()).isEqualTo(2);
        assertThat(shipment(order, S1).heldUnitsOf(cups(order))).isEqualTo(8);
        assertThat(shipment(order, S1).shortfallOpen()).isFalse();
        assertThat(order.deliveredInFullAt()).isEmpty();
        BigDecimal before = shipment(order, S1).amount();
        assertThat(shipment(order, S1).heldAmount()).isLessThan(before);

        order.recordHandover(new ShipmentHandover(MAKE_UP, List.of(new ShipmentHandover.Line(cups(order), 2)), day(5),
                STAFF));
        assertThat(order.status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(shipment(order, MAKE_UP).amount()).isPositive();
        assertThat(shipment(order, MAKE_UP).amount().add(shipment(order, S1).heldAmount())).isEqualByComparingTo(before);

        order.recordShipmentDelivered(MAKE_UP, day(6), STAFF);
        assertThat(order.status()).isEqualTo(OrderStatus.DELIVERED);
        assertThat(order.deliveredInFullAt()).contains(day(6));
    }

    @Test
    @DisplayName("owner 12/12/2026: a make-up cancelled with the rest moves its cartons from made up to reduced - "
            + "settled, nothing owed")
    void makeUpCancelledBecomesAReduction() {
        Order order = shortOfTwoCups();
        order.makeUpShortfall(S1, Map.of(cups(order), 2), day(3), STAFF);
        order.cancelMakeUp(S1, Map.of(cups(order), 2), day(4), STAFF);
        assertThat(shipment(order, S1).madeUpCartons()).isEmpty();
        assertThat(shipment(order, S1).reducedCartons()).containsEntry(cups(order), 2);
        assertThat(order.outstandingUnits()).isZero();
        assertThat(order.status()).isEqualTo(OrderStatus.DELIVERED);
    }

    @Test
    @DisplayName("a make-up carries no more than is missing; the make-up shipment carries no more than is owed")
    void makeUpBounded() {
        Order order = shortOfTwoCups();
        Throwable tooMany = catchThrowable(() -> order.makeUpShortfall(S1, Map.of(cups(order), 3), day(3), STAFF));
        assertThat(((BusinessException) tooMany).errorCode()).isEqualTo(ErrorCode.SHORTFALL_CARD_NOT_ACTIONABLE);
        order.makeUpShortfall(S1, Map.of(cups(order), 2), day(3), STAFF);
        Throwable overCarried = catchThrowable(() -> order.recordHandover(new ShipmentHandover(MAKE_UP,
                List.of(new ShipmentHandover.Line(cups(order), 3)), day(5), STAFF)));
        assertThat(((BusinessException) overCarried).errorCode()).isEqualTo(ErrorCode.ORDER_SHIPMENT_QUANTITY_EXCEEDED);
    }
}
