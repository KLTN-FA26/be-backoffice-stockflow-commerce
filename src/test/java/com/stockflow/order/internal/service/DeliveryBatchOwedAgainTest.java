package com.stockflow.order.internal.service;

import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.internal.domain.SalesContractStatus;
import com.stockflow.order.api.ShipmentHandover;
import com.stockflow.order.internal.domain.ContractParty;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderShipment;
import com.stockflow.order.internal.domain.SalesContract;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.stockflow.order.internal.service.OrderFixtures.NOW;
import static com.stockflow.order.internal.service.OrderFixtures.STAFF;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Redelivery spec §2.1.4 (G6) on {@link DeliveryBatchService#deliveredBatches(Order, SalesContract)}: a split batch -
 * one shipment delivered, one returned and owed again for Sales - is not delivered in full at the receipt, so its
 * installment after delivery does not fall due while nothing is decided. A shipment closed at its receipt (the carrier's
 * DAMAGED) still counts, as before.
 */
class DeliveryBatchOwedAgainTest {

    private static final UUID S1 = UUID.randomUUID();
    private static final UUID S2 = UUID.randomUUID();
    private static final UUID S3 = UUID.randomUUID();
    private static final UUID BATCH = UUID.randomUUID();

    private static Instant day(int days) {
        return NOW.plus(Duration.ofDays(days));
    }

    /** One batch of every unit; S1 (cups) delivered, S2 (lids) failed for {@code reason} and reported back. */
    private static Order splitBatch(DeliveryFailureReason reason) {
        Order order = OrderFixtures.released();
        order.decidePartialShipment(true);
        order.startPicking(STAFF, NOW);
        order.markPacked(NOW, STAFF);
        order.recordHandover(new ShipmentHandover(S1, List.of(new ShipmentHandover.Line(order.lines().get(0).id(), 10)),
                NOW, STAFF));
        order.recordHandover(new ShipmentHandover(S2, List.of(new ShipmentHandover.Line(order.lines().get(1).id(), 5)),
                NOW, STAFF));
        order.restoreShipments(order.shipments().stream().map(s -> new OrderShipment(s.id(), s.quantities(),
                s.amount(), s.handedOverAt(), s.handedOverBy(), s.status(), s.outcomeAt(), s.outcomeBy(),
                s.failureReason(), s.failureNote(), s.carriage()).restoreDeliveryBatch(BATCH)).toList());
        order.recordShipmentDelivered(S1, day(1), STAFF);
        order.recordShipmentDeliveryFailed(S2, reason, null, day(1), STAFF);
        order.recordShipmentReturned(S2, day(2), STAFF);
        return order;
    }

    private static SalesContract contract(Order order) {
        ContractParty party = new ContractParty("Cong ty", "0312345678", "HCM", "Nguyen A", "Giam doc");
        DeliveryBatch batch = new DeliveryBatch(BATCH, 1, LocalDate.of(2026, 10, 28), LocalDate.of(2026, 10, 30),
                List.of(new DeliveryBatch.Line(UUID.randomUUID(), order.lines().get(0).id(), 10),
                        new DeliveryBatch.Line(UUID.randomUUID(), order.lines().get(1).id(), 5)));
        return SalesContract.restore(UUID.randomUUID(), "HD-1", order.id().value(), SalesContractStatus.SIGNED, party,
                party, 2, List.of(batch), List.of(), NOW, STAFF, null, null, null, null, NOW, STAFF, null, null, null,
                null, 0L);
    }

    @Test
    @DisplayName("owed again at the receipt: the batch is not delivered in full")
    void anOwedAgainShipmentIsNotDelivered() {
        Order order = splitBatch(DeliveryFailureReason.REFUSED);
        order.awaitDecisionOnReturn(S2, day(4), STAFF);

        assertThat(DeliveryBatchService.deliveredBatches(order, contract(order))).isEmpty();
    }

    /** S2's units handed over again on S3, of the same batch, in {@code status} as of day 7. */
    private static Order redelivered(com.stockflow.order.api.OrderShipmentStatus status) {
        Order order = splitBatch(DeliveryFailureReason.REFUSED);
        order.awaitDecisionOnReturn(S2, day(4), STAFF);
        order.redeliveredUnitsOf(S2, day(6));
        OrderShipment again = new OrderShipment(S3, java.util.Map.of(order.lines().get(1).id(), 5),
                java.math.BigDecimal.ONE, day(6), STAFF, status,
                status == com.stockflow.order.api.OrderShipmentStatus.HANDED_OVER ? null : day(7),
                status == com.stockflow.order.api.OrderShipmentStatus.HANDED_OVER ? null : STAFF,
                status == com.stockflow.order.api.OrderShipmentStatus.RETURNED ? DeliveryFailureReason.CUSTOMER_ABSENT
                        : null, null, null).restoreDeliveryBatch(BATCH);
        java.util.List<OrderShipment> all = new java.util.ArrayList<>(order.shipments());
        all.add(again);
        order.restoreShipments(all);
        return order;
    }

    @Test
    @DisplayName("review M3 / S4: a split batch whose returned part is handed over again is not delivered at that "
            + "handover - its units count through the redelivery shipment")
    void aRedeliveryHandedOverDoesNotDeliverTheBatch() {
        Order order = redelivered(com.stockflow.order.api.OrderShipmentStatus.HANDED_OVER);

        assertThat(DeliveryBatchService.deliveredBatches(order, contract(order))).isEmpty();
    }

    @Test
    @DisplayName("review M3 / S4: the redelivery delivered delivers the batch, as of that delivery")
    void aRedeliveryDeliveredDeliversTheBatch() {
        Order order = redelivered(com.stockflow.order.api.OrderShipmentStatus.DELIVERED);

        assertThat(DeliveryBatchService.deliveredBatches(order, contract(order))).containsEntry(BATCH, day(7));
    }

    @Test
    @DisplayName("review M3 / S4 (G6): a redelivery that comes back again leaves the batch not delivered")
    void aRedeliveryBackAgainLeavesTheBatchUndelivered() {
        Order order = redelivered(com.stockflow.order.api.OrderShipmentStatus.RETURNED);

        assertThat(DeliveryBatchService.deliveredBatches(order, contract(order))).isEmpty();
    }

    @Test
    @DisplayName("closed and settled at the receipt (DAMAGED): delivered in full as of the receipt, as before")
    void aClosedShipmentStillCounts() {
        Order order = splitBatch(DeliveryFailureReason.DAMAGED);
        order.closeReturnedShipment(S2, day(4), day(4), STAFF);

        assertThat(DeliveryBatchService.deliveredBatches(order, contract(order))).containsEntry(BATCH, day(4));
    }
}
