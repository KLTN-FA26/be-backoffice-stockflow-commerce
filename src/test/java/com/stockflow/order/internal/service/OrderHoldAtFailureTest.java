package com.stockflow.order.internal.service;

import com.stockflow.customer.api.CustomerService;
import com.stockflow.design.api.DesignService;
import com.stockflow.inventory.api.InventoryService;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.HoldReason;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.ShipmentHandover;
import com.stockflow.order.internal.domain.CancellationRequestRepository;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.OrderShipment;
import com.stockflow.order.internal.entity.OrderHoldJpaEntity;
import com.stockflow.order.internal.repository.OrderHoldJpaRepository;
import com.stockflow.order.internal.repository.OrderSearchRepository;
import com.stockflow.payment.api.PaymentService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.stockflow.order.internal.service.OrderFixtures.NOW;
import static com.stockflow.order.internal.service.OrderFixtures.STAFF;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WF-05 redelivery, team decision 2026-12-02: the order is ON_HOLD for {@code DELIVERY_FAILED} from the moment a
 * delivery of it fails for a reason Sales decide - not from the return receipt - and stays so through the receipt and
 * any putaway, until Sales decide. Carrier faults (LOST, DAMAGED) keep their path; a failure undone before any case
 * opened (delivered after all) lifts the hold the system put on.
 */
class OrderHoldAtFailureTest {

    private static final UUID S1 = UUID.randomUUID();
    private static final UUID S2 = UUID.randomUUID();

    private static Instant day(int days) {
        return NOW.plus(Duration.ofDays(days));
    }

    /** Cups on S1, lids on S2, both handed over: every unit with the carrier. */
    private static Order bothHandedOver() {
        Order order = OrderFixtures.released();
        order.decidePartialShipment(true);
        order.startPicking(STAFF, NOW);
        order.markPacked(NOW, STAFF);
        order.recordHandover(new ShipmentHandover(S1, List.of(new ShipmentHandover.Line(order.lines().get(0).id(), 10)),
                NOW, STAFF));
        order.recordHandover(new ShipmentHandover(S2, List.of(new ShipmentHandover.Line(order.lines().get(1).id(), 5)),
                NOW, STAFF));
        order.pullDomainEvents();
        order.pullTransitions();
        return order;
    }

    private static OrderShipment shipment(Order order, UUID id) {
        return order.shipments().stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
    }

    @Nested
    @DisplayName("the aggregate")
    class Aggregate {

        @ParameterizedTest
        @EnumSource(value = DeliveryFailureReason.class, names = {"CUSTOMER_ABSENT", "REFUSED", "WRONG_ADDRESS",
                "OTHER"})
        @DisplayName("every reason Sales decide holds the order at the failure itself, from DELIVERY_FAILED, nothing "
                + "closed or settled")
        void failureHoldsTheOrder(DeliveryFailureReason reason) {
            Order order = bothHandedOver();
            order.recordShipmentDelivered(S1, day(1), STAFF);
            order.recordShipmentDeliveryFailed(S2, reason, reason == DeliveryFailureReason.OTHER ? "xe hỏng" : null,
                    day(1), STAFF);
            assertThat(order.status()).isEqualTo(OrderStatus.DELIVERY_FAILED);
            assertThat(order.failedDeliveryAwaitsSales()).isTrue();

            Optional<Order.HoldForDecision> hold = order.holdForFailedDelivery(day(1), STAFF);

            assertThat(hold).contains(new Order.HoldForDecision(true, false, reason.name()));
            assertThat(order.status()).isEqualTo(OrderStatus.ON_HOLD);
            assertThat(order.holdReason()).isEqualTo(HoldReason.DELIVERY_FAILED);
            assertThat(order.statusBeforeHold()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
            assertThat(order.deliveryFailureReason()).as("ck_order_delivery_failure: only with that status").isNull();
            OrderShipment s2 = shipment(order, S2);
            assertThat(s2.holdsUnits()).as("the units stay on the shipment until its receipt").isTrue();
            assertThat(s2.closedGoodsValue()).isNull();
            assertThat(shipment(order, S1).status()).as("what was delivered stays delivered")
                    .isEqualTo(com.stockflow.order.api.OrderShipmentStatus.DELIVERED);
            assertThat(order.pullTransitions()).extracting(t -> t.to()).endsWith(OrderStatus.ON_HOLD);
        }

        @ParameterizedTest
        @EnumSource(value = DeliveryFailureReason.class, names = {"LOST", "DAMAGED"})
        @DisplayName("the carrier's own faults keep their path: no hold")
        void carrierFaultsKeepTheirPath(DeliveryFailureReason reason) {
            Order order = bothHandedOver();
            order.recordShipmentDeliveryFailed(S2, reason, null, day(1), STAFF);

            assertThat(order.failedDeliveryAwaitsSales()).isFalse();
            assertThat(order.holdForFailedDelivery(day(1), STAFF)).isEmpty();
            assertThat(order.status()).isNotEqualTo(OrderStatus.ON_HOLD);
        }

        @Test
        @DisplayName("another shipment still on its way: held from SHIPPED, and it may still be delivered meanwhile "
                + "(several shipments / partial delivery)")
        void heldWhileAnotherShipmentTravels() {
            Order order = bothHandedOver();
            order.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.CUSTOMER_ABSENT, null, day(1), STAFF);
            assertThat(order.status()).isEqualTo(OrderStatus.SHIPPED);

            assertThat(order.holdForFailedDelivery(day(1), STAFF)).isPresent();
            order.recordShipmentDelivered(S1, day(2), STAFF);

            assertThat(order.status()).isEqualTo(OrderStatus.ON_HOLD);
            assertThat(shipment(order, S1).status()).isEqualTo(com.stockflow.order.api.OrderShipmentStatus.DELIVERED);
            assertThat(order.deliveryFailureHoldUndone()).as("S2 still waits").isFalse();
        }

        @Test
        @DisplayName("reported back and received: still ON_HOLD, nothing raised twice, the units owed again (receipt "
                + "after the hold)")
        void receiptKeepsTheHold() {
            Order order = bothHandedOver();
            order.recordShipmentDelivered(S1, day(1), STAFF);
            order.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.REFUSED, null, day(1), STAFF);
            order.holdForFailedDelivery(day(1), STAFF);
            order.recordShipmentReturned(S2, day(2), STAFF);
            assertThat(order.holdForFailedDelivery(day(2), STAFF))
                    .contains(new Order.HoldForDecision(false, false, "REFUSED"));

            Order.HoldForDecision atReceipt = order.awaitDecisionOnReturn(S2, day(3), STAFF);

            assertThat(atReceipt.raised()).isFalse();
            assertThat(order.status()).isEqualTo(OrderStatus.ON_HOLD);
            assertThat(order.holdReason()).isEqualTo(HoldReason.DELIVERY_FAILED);
            assertThat(shipment(order, S2).owedAgain()).isTrue();
            assertThat(order.deliveryFailureHoldUndone()).as("no failure pending, but the case decides; the service "
                    + "checks it is not OPEN").isTrue();
        }

        @Test
        @DisplayName("delivered after all (the carrier's retry): the hold can be lifted, and the order follows its "
                + "shipments to DELIVERED")
        void retryUndoesTheFailure() {
            Order order = bothHandedOver();
            order.recordShipmentDelivered(S1, day(1), STAFF);
            order.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.CUSTOMER_ABSENT, null, day(1), STAFF);
            order.holdForFailedDelivery(day(1), STAFF);

            order.recordShipmentDelivered(S2, day(2), STAFF);
            assertThat(order.status()).as("held until lifted").isEqualTo(OrderStatus.ON_HOLD);
            assertThat(order.deliveryFailureHoldUndone()).isTrue();

            order.liftUndoneDeliveryFailure(OrderServiceImpl.FAILURE_UNDONE_NOTE, null, day(2));

            assertThat(order.status()).isEqualTo(OrderStatus.DELIVERED);
            assertThat(order.holdReason()).isNull();
        }

        @Test
        @DisplayName("a hold of another reason in force is superseded (the caller suspends its row), not resolved")
        void supersedesAnotherHold() {
            Order order = OrderFixtures.released();
            order.decidePartialShipment(true);
            order.startPicking(STAFF, NOW);
            order.recordHandover(new ShipmentHandover(S1, List.of(new ShipmentHandover.Line(
                    order.lines().get(0).id(), 10)), NOW, STAFF));
            assertThat(order.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
            order.putOnHold(HoldReason.ADDRESS, "khách đổi địa chỉ", STAFF, NOW);
            order.recordShipmentDeliveryFailed(S1, DeliveryFailureReason.WRONG_ADDRESS, null, day(1), STAFF);

            assertThat(order.holdForFailedDelivery(day(1), STAFF))
                    .contains(new Order.HoldForDecision(true, true, "WRONG_ADDRESS"));
            assertThat(order.holdReason()).isEqualTo(HoldReason.DELIVERY_FAILED);
            assertThat(order.statusBeforeHold()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        }

        @Test
        @DisplayName("a delivery corrected to a failure (the carrier reported it wrongly) holds the order too")
        void correctedToFailureHolds() {
            Order order = bothHandedOver();
            order.recordShipmentDelivered(S1, day(1), STAFF);
            order.recordShipmentDelivered(S2, day(1), STAFF);
            order.correctShipmentToFailed(S2, DeliveryFailureReason.CUSTOMER_ABSENT, null, day(2), STAFF);
            assertThat(order.canAwaitDecision()).isTrue();
            order.holdForFailedDelivery(day(2), STAFF);
            assertThat(order.status()).isEqualTo(OrderStatus.ON_HOLD);
        }
    }

    @Nested
    @DisplayName("OrderServiceImpl")
    class Service {

        private final OrderRepository repository = mock(OrderRepository.class);
        private final OrderHoldJpaRepository holds = mock(OrderHoldJpaRepository.class);
        private final DeliveryFailureCases cases = mock(DeliveryFailureCases.class);
        private final PaymentService paymentService = mock(PaymentService.class);
        @SuppressWarnings("unchecked")
        private final OrderServiceImpl service = new OrderServiceImpl(repository, mock(OrderSearchRepository.class),
                mock(InventoryService.class), mock(OrderEventPublisher.class), Clock.fixed(NOW, ZoneOffset.UTC),
                mock(DesignService.class), holds, mock(CustomerService.class),
                mock(CancellationRequestRepository.class), paymentService,
                mock(com.stockflow.product.api.CustomerSkus.class),
                mock(com.stockflow.order.internal.domain.SalesContractRepository.class),
                mock(DeliveryBatchService.class), mock(com.stockflow.order.internal.domain.DeliveryBatchRecords.class),
                cases, mock(org.springframework.beans.factory.ObjectProvider.class),
                mock(com.stockflow.order.internal.repository.OrderRemainderClosureJpaRepository.class));

        {
            when(paymentService.installmentStanding(any())).thenAnswer(call ->
                    com.stockflow.payment.api.InstallmentStanding.none(call.getArgument(0)));
            // As the adapter: the case saved is the case kept (OrderServiceImpl tells the chat of it, D11.3).
            when(cases.save(any())).thenAnswer(call -> call.getArgument(0));
        }

        private Order loaded(Order order) {
            when(repository.findByIdForUpdate(order.id())).thenReturn(Optional.of(order));
            when(repository.findById(order.id())).thenReturn(Optional.of(order));
            when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
            return order;
        }

        @Test
        @DisplayName("scenario 1: CUSTOMER_ABSENT recorded -> ON_HOLD at once, a DELIVERY_FAILED hold row written by "
                + "whoever recorded it")
        void customerAbsentHoldsAtTheFailure() {
            Order order = loaded(bothHandedOver());

            OrderSummary summary = service.recordShipmentDeliveryFailed(order.id().value(), S2,
                    DeliveryFailureReason.CUSTOMER_ABSENT, null, day(1), STAFF);

            assertThat(summary.status()).isEqualTo(OrderStatus.ON_HOLD);
            ArgumentCaptor<OrderHoldJpaEntity> row = ArgumentCaptor.forClass(OrderHoldJpaEntity.class);
            verify(holds, atLeastOnce()).save(row.capture());
            assertThat(row.getAllValues()).anySatisfy(r -> {
                assertThat(r.getReason()).isEqualTo("DELIVERY_FAILED");
                assertThat(r.getNote()).isEqualTo("CUSTOMER_ABSENT");
                assertThat(r.getRaisedBy()).isEqualTo(STAFF);
            });
        }

        @Test
        @DisplayName("scenario 2: another reason (OTHER, from a truck carrier's report) holds too")
        void otherReasonHolds() {
            Order order = loaded(bothHandedOver());

            OrderSummary summary = service.recordShipmentDeliveryFailed(order.id().value(), S2,
                    DeliveryFailureReason.OTHER, "xe tải báo hoàn", day(1), null);

            assertThat(summary.status()).isEqualTo(OrderStatus.ON_HOLD);
        }

        @Test
        @DisplayName("a carrier's LOST is not held: it keeps the old settlement path")
        void lostIsNotHeld() {
            Order order = loaded(bothHandedOver());

            OrderSummary summary = service.recordShipmentDeliveryFailed(order.id().value(), S2,
                    DeliveryFailureReason.LOST, null, day(1), STAFF);

            assertThat(summary.status()).isNotEqualTo(OrderStatus.ON_HOLD);
            verify(holds, never()).save(any());
        }

        @Test
        @DisplayName("reported back after the failure: still ON_HOLD, no second hold row, its case opened")
        void returnedKeepsTheHold() {
            Order order = loaded(bothHandedOver());
            service.recordShipmentDeliveryFailed(order.id().value(), S2, DeliveryFailureReason.REFUSED, null, day(1),
                    STAFF);
            org.mockito.Mockito.clearInvocations(holds);

            OrderSummary summary = service.recordShipmentReturned(order.id().value(), S2, day(2), STAFF);

            assertThat(summary.status()).isEqualTo(OrderStatus.ON_HOLD);
            verify(holds, never()).save(any());
            verify(cases).save(any());
        }

        @Test
        @DisplayName("delivered after all, no case open: the system lifts the hold it put on and the order is "
                + "DELIVERED")
        void deliveredAfterAllLiftsTheHold() {
            Order order = loaded(bothHandedOver());
            service.recordShipmentDelivered(order.id().value(), S1, day(1), STAFF);
            service.recordShipmentDeliveryFailed(order.id().value(), S2, DeliveryFailureReason.CUSTOMER_ABSENT, null,
                    day(1), STAFF);
            assertThat(order.status()).isEqualTo(OrderStatus.ON_HOLD);
            when(cases.ofOrder(order.id().value())).thenReturn(List.of());

            OrderSummary summary = service.recordShipmentDelivered(order.id().value(), S2, day(2), STAFF);

            assertThat(summary.status()).isEqualTo(OrderStatus.DELIVERED);
        }

        @Test
        @DisplayName("P7a: a failure recorded OTHER then corrected to the carrier's DAMAGED, its case OPEN from the "
                + "failure and its goods not back - nothing waits for Sales, so the correction lifts the hold")
        void correctedToTheCarriersReasonLiftsTheHoldDespiteItsOpenCase() {
            Order order = loaded(bothHandedOver());
            service.recordShipmentDeliveryFailed(order.id().value(), S2, DeliveryFailureReason.OTHER, "xe báo hoàn",
                    day(1), STAFF);
            assertThat(order.status()).isEqualTo(OrderStatus.ON_HOLD);
            var opened = com.stockflow.order.internal.domain.DeliveryFailureCase.openOnFailure(UUID.randomUUID(),
                    order.id().value(), S2, null, UUID.randomUUID(), DeliveryFailureReason.OTHER, "xe báo hoàn",
                    java.util.Map.of(order.lines().get(1).id(), 5), day(1), java.time.LocalDate.of(2026, 1, 2),
                    java.time.LocalDate.of(2026, 1, 9));
            when(cases.findByShipment(S2)).thenReturn(Optional.of(opened));
            when(cases.ofOrder(order.id().value())).thenReturn(List.of(opened));

            OrderSummary summary = service.correctShipmentFailureReason(order.id().value(), S2,
                    DeliveryFailureReason.DAMAGED, null, STAFF);

            assertThat(summary.status()).as("S2 failed, S1 still out").isEqualTo(OrderStatus.SHIPPED);
            assertThat(order.holdReason()).isNull();
            assertThat(opened.status()).as("the case waits for its receipt")
                    .isEqualTo(com.stockflow.order.internal.domain.DeliveryFailureCase.Status.OPEN);
        }

        @Test
        @DisplayName("P7a: a case OPEN for a reason Sales decide keeps the hold the failure raised")
        void anOpenCaseForSalesKeepsTheHold() {
            Order order = loaded(bothHandedOver());
            service.recordShipmentDeliveryFailed(order.id().value(), S2, DeliveryFailureReason.OTHER, "xe báo hoàn",
                    day(1), STAFF);
            var opened = com.stockflow.order.internal.domain.DeliveryFailureCase.openOnFailure(UUID.randomUUID(),
                    order.id().value(), S2, null, UUID.randomUUID(), DeliveryFailureReason.OTHER, "xe báo hoàn",
                    java.util.Map.of(order.lines().get(1).id(), 5), day(1), java.time.LocalDate.of(2026, 1, 2),
                    java.time.LocalDate.of(2026, 1, 9));
            when(cases.findByShipment(S2)).thenReturn(Optional.of(opened));
            when(cases.ofOrder(order.id().value())).thenReturn(List.of(opened));

            OrderSummary summary = service.correctShipmentFailureReason(order.id().value(), S2,
                    DeliveryFailureReason.REFUSED, null, STAFF);

            assertThat(summary.status()).isEqualTo(OrderStatus.ON_HOLD);
            assertThat(order.holdReason()).isEqualTo(HoldReason.DELIVERY_FAILED);
        }
    }
}
