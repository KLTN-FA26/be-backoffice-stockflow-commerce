package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.OrderShipmentStatus;
import com.stockflow.order.api.ShipmentHandover;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P7c, fixing P7a (kltn-docs 17 §4.15 step 64, row "Chấm dứt": "Ghi được từ khi ca mở, kể cả khi hàng chưa về"): a
 * termination before the goods are back takes in the units of a shipment the driver recorded DELIVERY_FAILED - still
 * riding back, its receipt not confirmed - so the closure of the rest closes them too; a LOST shipment is not taken in
 * (the carrier's, closed on its own). {@code ck_order_shipment_units_closed} / {@code check_order_shipment_units_closed}
 * (V20270401001000) say it again.
 */
class OrderTerminationBeforeGoodsBackTest {

    private static final Instant T0 = Instant.parse("2026-12-11T03:00:00Z");
    private static final UUID STAFF = UUID.randomUUID();
    private static final UUID S1 = UUID.randomUUID();
    private static final UUID S2 = UUID.randomUUID();

    /** 10 cups on S1 and 5 lids on S2, both handed over. */
    private static Order shipped() {
        Order order = Order.draft(OrderNumber.of(LocalDate.of(2026, 12, 11), 11), UUID.randomUUID(), UUID.randomUUID(),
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
        return order;
    }

    private static OrderShipment shipment(Order order, UUID id) {
        return order.shipments().stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("a shipment the driver recorded failed, its goods still riding back, is taken in: its units owed "
            + "again for the closure of the rest, no longer pending")
    void aFailedShipmentOnItsWayBackIsTakenIn() {
        Order order = shipped();
        order.recordShipmentDeliveryFailed(S1, DeliveryFailureReason.CUSTOMER_ABSENT, null, T0.plusSeconds(60), STAFF);
        assertThat(shipment(order, S1).pending()).isTrue();

        Instant at = T0.plus(Duration.ofHours(2));
        assertThat(order.releaseReturnsOnTheirWay(at, STAFF)).containsExactly(S1);
        OrderShipment failed = shipment(order, S1);
        assertThat(failed.status()).as("still DELIVERY_FAILED until its receipt").isEqualTo(
                OrderShipmentStatus.DELIVERY_FAILED);
        assertThat(failed.owedAgain()).isTrue();
        assertThat(failed.awaitsDecision()).isTrue();
        assertThat(failed.pending()).isFalse();
        assertThat(order.outstandingUnits()).as("the cups are owed again, for the closure to close").isEqualTo(10);
        assertThat(order.releaseReturnsOnTheirWay(at, STAFF)).as("once").isEmpty();
    }

    @Test
    @DisplayName("a LOST shipment is not taken in - it is the carrier's, closed on its own")
    void aLostShipmentIsNotTakenIn() {
        Order order = shipped();
        order.recordShipmentDeliveryFailed(S1, DeliveryFailureReason.LOST, null, T0.plusSeconds(60), STAFF);
        assertThat(order.releaseReturnsOnTheirWay(T0.plus(Duration.ofHours(2)), STAFF)).isEmpty();
        assertThat(shipment(order, S1).holdsUnits()).isTrue();
    }
}
