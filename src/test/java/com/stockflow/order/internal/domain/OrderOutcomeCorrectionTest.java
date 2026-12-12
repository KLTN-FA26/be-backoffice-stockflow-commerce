package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.OrderShipmentStatus;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.ShipmentHandover;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * P6 on the aggregate (kltn-docs 09 §4.3 step 10, §5.1; 17 §5.1 row Delivered; E17): the warehouse manager's
 * correction of a delivery result moves the order as a delivery recorded would - a delivery with exceptions does not
 * deliver it (an order DELIVERED goes back to SHIPPED), a delivery of every carton may deliver it in full
 * ({@code OrderDelivered}), a failure takes the failure path - and the cartons received per line follow.
 */
class OrderOutcomeCorrectionTest {

    private static final Instant T0 = Instant.parse("2026-12-11T03:00:00Z");
    private static final UUID STAFF = UUID.randomUUID();
    private static final UUID S1 = UUID.randomUUID();
    private static final LocalDate DAY = LocalDate.of(2026, 12, 12);

    /** 10 cartons of cups (a line not ordered by carton counts a carton a unit), on one shipment, handed over. */
    private static Order oneShipment() {
        Order order = Order.draft(OrderNumber.of(LocalDate.of(2026, 12, 11), 9), UUID.randomUUID(), UUID.randomUUID(),
                List.of(Order.line(new Sku("CUP-12OZ"), 10, Money.vnd(20_000), null)), T0);
        order.lines().forEach(line -> order.attachReservations(line.id(), List.of(UUID.randomUUID())));
        order.sendContract(STAFF, T0);
        order.contractSigned(false, false, STAFF, T0);
        UUID warehouse = UUID.randomUUID();
        order.chooseShippingWarehouse(warehouse, true, STAFF, T0);
        order.release(warehouse, "HCM", STAFF, T0);
        order.startPicking(STAFF, T0);
        order.markPacked(T0, STAFF);
        order.recordHandover(new ShipmentHandover(S1, List.of(new ShipmentHandover.Line(order.lines().get(0).id(),
                10)), T0, STAFF));
        order.pullDomainEvents();
        order.pullTransitions();
        return order;
    }

    private static Instant day(int days) {
        return T0.plus(Duration.ofDays(days));
    }

    private static OrderShipment shipment(Order order) {
        return order.shipments().stream().filter(s -> s.id().equals(S1)).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("17 §5.1 row Delivered: DELIVERED corrected to a delivery with exceptions - the order back to SHIPPED, "
            + "no longer delivered in full; the cartons received per line kept")
    void deliveredToExceptions() {
        Order order = oneShipment();
        UUID cups = order.lines().get(0).id();
        order.recordShipmentDelivered(S1, day(1), STAFF);
        assertThat(order.status()).isEqualTo(OrderStatus.DELIVERED);
        assertThat(order.receivedCartonsOf(S1)).containsEntry(cups, 10);
        order.pullDomainEvents();

        assertThat(order.correctShipmentToExceptions(S1, 8, Map.of(cups, 8), DAY, day(1), STAFF)).isTrue();

        assertThat(order.status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(order.deliveredInFullAt()).isEmpty();
        assertThat(shipment(order).status()).isEqualTo(OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS);
        assertThat(shipment(order).deliveredOn()).as("the same delivery: its day stays").isEqualTo(DAY);
        assertThat(order.receivedCartonsOf(S1)).containsEntry(cups, 8);
        assertThat(order.pullDomainEvents()).noneMatch(OrderEvent.Delivered.class::isInstance);
    }

    @Test
    @DisplayName("a delivery with exceptions corrected to every carton received - delivered in full, OrderDelivered")
    void exceptionsToDelivered() {
        Order order = oneShipment();
        UUID cups = order.lines().get(0).id();
        order.recordShipmentDeliveredWithExceptions(S1, 8, Map.of(cups, 8), DAY, day(1), STAFF);
        assertThat(order.status()).isEqualTo(OrderStatus.SHIPPED);

        assertThat(order.correctShipmentToDelivered(S1, day(1), STAFF)).isTrue();

        assertThat(order.status()).isEqualTo(OrderStatus.DELIVERED);
        assertThat(shipment(order).receivedCartons()).isEmpty();
        assertThat(order.receivedCartonsOf(S1)).containsEntry(cups, 10);
        assertThat(order.pullDomainEvents()).anyMatch(OrderEvent.Delivered.class::isInstance);
    }

    @Test
    @DisplayName("the cartons of a delivery with exceptions corrected: the new count; the same again changes nothing")
    void cartonsCorrected() {
        Order order = oneShipment();
        UUID cups = order.lines().get(0).id();
        order.recordShipmentDeliveredWithExceptions(S1, 8, Map.of(cups, 8), DAY, day(1), STAFF);

        assertThat(order.correctShipmentToExceptions(S1, 9, Map.of(cups, 9), DAY, day(1), STAFF)).isTrue();
        assertThat(order.receivedCartonsOf(S1)).containsEntry(cups, 9);
        assertThat(order.correctShipmentToExceptions(S1, 9, Map.of(cups, 9), DAY, day(1), STAFF)).isFalse();
        Throwable tooMany = catchThrowable(() -> order.correctShipmentToExceptions(S1, 11, Map.of(cups, 11), DAY,
                day(1), STAFF));
        assertThat(((BusinessException) tooMany).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("a delivery with exceptions corrected to a failure - the cartons received go, the failure path")
    void exceptionsToFailure() {
        Order order = oneShipment();
        UUID cups = order.lines().get(0).id();
        order.recordShipmentDeliveredWithExceptions(S1, 8, Map.of(cups, 8), DAY, day(1), STAFF);

        assertThat(order.correctShipmentToFailed(S1, DeliveryFailureReason.CUSTOMER_ABSENT, null, day(2), STAFF))
                .isTrue();

        assertThat(shipment(order).status()).isEqualTo(OrderShipmentStatus.DELIVERY_FAILED);
        assertThat(shipment(order).receivedCartons()).isEmpty();
        assertThat(order.receivedCartonsOf(S1)).containsEntry(cups, 0);
        assertThat(order.deliveredSomething()).isFalse();
    }

    @Test
    @DisplayName("a failure corrected to a delivery with exceptions - dated the delivery it stands for")
    void failureToExceptions() {
        Order order = oneShipment();
        UUID cups = order.lines().get(0).id();
        order.recordShipmentDeliveryFailed(S1, DeliveryFailureReason.CUSTOMER_ABSENT, null, day(1), STAFF);

        assertThat(order.correctShipmentToExceptions(S1, 4, Map.of(cups, 4), DAY, day(1), STAFF)).isTrue();

        assertThat(shipment(order).status()).isEqualTo(OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS);
        assertThat(shipment(order).failureReason()).isNull();
        assertThat(shipment(order).deliveredOn()).isEqualTo(DAY);
        assertThat(order.deliveredSomething()).isTrue();
    }

    @Test
    @DisplayName("E17, q2: once the order completed, its delivery results are no longer corrected")
    void notOnceCompleted() {
        Order order = oneShipment();
        order.requireDeliveriesCorrectable();
        order.recordShipmentDelivered(S1, day(1), STAFF);
        order.restoreLifecycle(null, null, null, T0, day(1), null, day(30), null, null);
        Throwable refused = catchThrowable(order::requireDeliveriesCorrectable);
        assertThat(((BusinessException) refused).errorCode())
                .isEqualTo(ErrorCode.DELIVERY_CORRECTION_ORDER_COMPLETED);
    }

    @Test
    @DisplayName("09 §5.1: every direction between the three results, a delivery with exceptions to itself")
    void theDirections() {
        assertThat(OrderShipmentStatus.DELIVERED.correctableTo(OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS)).isTrue();
        assertThat(OrderShipmentStatus.DELIVERY_FAILED.correctableTo(OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS))
                .isTrue();
        assertThat(OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS
                .correctableTo(OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS)).isTrue();
        assertThat(OrderShipmentStatus.RETURNED.correctableTo(OrderShipmentStatus.DELIVERED)).isFalse();
        assertThat(OrderShipmentStatus.HANDED_OVER.correctableTo(OrderShipmentStatus.DELIVERED)).isFalse();
    }
}
