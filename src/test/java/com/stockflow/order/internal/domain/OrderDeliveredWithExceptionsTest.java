package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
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
 * P5 on the aggregate (kltn-docs 09 §4.3 step 4, BR-46; 17 §5.1): a shipment delivered with exceptions keeps the cartons
 * received and does not move the order - it stays SHIPPED (or PARTIALLY_FULFILLED), never DELIVERED, never delivered in
 * full, so no {@code OrderDelivered} and nothing comes due (P6, P8 decide the money) - and it delivered something (the
 * contract completes, Q-6).
 */
class OrderDeliveredWithExceptionsTest {

    private static final Instant T0 = Instant.parse("2026-12-11T03:00:00Z");
    private static final UUID STAFF = UUID.randomUUID();
    private static final UUID S1 = UUID.randomUUID();
    private static final UUID S2 = UUID.randomUUID();
    private static final LocalDate DAY = LocalDate.of(2026, 12, 12);

    /** 10 cups and 5 lids, packed, split shipments allowed; cups on S1, lids on S2, both handed over. */
    private static Order twoShipments() {
        Order order = Order.draft(OrderNumber.of(LocalDate.of(2026, 12, 11), 7), UUID.randomUUID(), UUID.randomUUID(),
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
        order.recordHandover(new ShipmentHandover(S1, List.of(new ShipmentHandover.Line(order.lines().get(0).id(), 10)),
                T0, STAFF));
        order.recordHandover(new ShipmentHandover(S2, List.of(new ShipmentHandover.Line(order.lines().get(1).id(), 5)),
                T0, STAFF));
        order.pullDomainEvents();
        order.pullTransitions();
        return order;
    }

    private static Instant day(int days) {
        return T0.plus(Duration.ofDays(days));
    }

    private static OrderShipment shipment(Order order, UUID id) {
        return order.shipments().stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("17 §5.1: delivered with exceptions does not move the order - SHIPPED, and still SHIPPED once the "
            + "other shipment arrives: never DELIVERED, never delivered in full, no OrderDelivered for it")
    void partlyFulfilledNotDelivered() {
        Order order = twoShipments();
        UUID cups = order.lines().get(0).id();
        assertThat(order.recordShipmentDeliveredWithExceptions(S1, 8, Map.of(cups, 8), DAY, day(1), STAFF)).isTrue();
        assertThat(order.status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(shipment(order, S1).status()).isEqualTo(OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS);
        assertThat(shipment(order, S1).receivedPackageCount()).isEqualTo(8);
        assertThat(shipment(order, S1).receivedCartons()).containsEntry(cups, 8);
        assertThat(shipment(order, S1).deliveredOn()).isEqualTo(DAY);
        assertThat(order.pullDomainEvents()).noneMatch(OrderEvent.Delivered.class::isInstance);

        order.recordShipmentDelivered(S2, day(2), STAFF);
        assertThat(order.status()).as("the shortfall waits: not DELIVERED (17 §5.1)").isEqualTo(OrderStatus.SHIPPED);
        assertThat(order.deliveredInFullAt()).as("the shortfall waits (P7, P8)").isEmpty();
        assertThat(order.deliveredAt()).isNull();
        assertThat(order.deliveriesOver()).isFalse();
        assertThat(order.deliveredSomething()).isTrue();
        assertThat(shipment(order, S2).deliveredOn()).isEqualTo(LocalDate.of(2026, 12, 13));
    }

    @Test
    @DisplayName("Q-6: a shipment delivered with exceptions alone delivered something")
    void deliveredSomething() {
        Order order = twoShipments();
        assertThat(order.deliveredSomething()).isFalse();
        order.recordShipmentDeliveredWithExceptions(S2, 1, Map.of(order.lines().get(1).id(), 1), DAY, day(1), STAFF);
        assertThat(order.deliveredSomething()).isTrue();
    }

    @Test
    @DisplayName("once: the same again changes nothing; a shipment with another outcome cannot become it")
    void once() {
        Order order = twoShipments();
        UUID cups = order.lines().get(0).id();
        order.recordShipmentDeliveredWithExceptions(S1, 8, Map.of(cups, 8), DAY, day(1), STAFF);
        assertThat(order.recordShipmentDeliveredWithExceptions(S1, 8, Map.of(cups, 8), DAY, day(1), STAFF)).isFalse();
        order.recordShipmentDelivered(S2, day(1), STAFF);
        Throwable thrown = catchThrowable(() -> order.recordShipmentDeliveredWithExceptions(S2, 1,
                Map.of(order.lines().get(1).id(), 1), DAY, day(1), STAFF));
        assertThat(((BusinessException) thrown).errorCode()).isEqualTo(ErrorCode.ORDER_SHIPMENT_INVALID_TRANSITION);
    }

    @Test
    @DisplayName("the cartons received of a line are within what the shipment carried of it, and at least one")
    void withinTheShipment() {
        Order order = twoShipments();
        UUID cups = order.lines().get(0).id();
        Throwable tooMany = catchThrowable(() -> order.recordShipmentDeliveredWithExceptions(S1, 11, Map.of(cups, 11),
                DAY, day(1), STAFF));
        assertThat(((BusinessException) tooMany).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        Throwable none = catchThrowable(() -> order.recordShipmentDeliveredWithExceptions(S1, 0, Map.of(cups, 0), DAY,
                day(1), STAFF));
        assertThat(((BusinessException) none).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("17 §5.1: the other shipment delivered first, then one with exceptions - still SHIPPED, never DELIVERED")
    void deliveredFirstThenExceptions() {
        Order order = twoShipments();
        UUID cups = order.lines().get(0).id();
        order.recordShipmentDelivered(S2, day(1), STAFF);
        order.recordShipmentDeliveredWithExceptions(S1, 8, Map.of(cups, 8), DAY, day(1), STAFF);
        assertThat(order.status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(order.deliveredSomething()).isTrue();
    }
}
