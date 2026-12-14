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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P7c (owner decision 12/12/2026, kltn-docs 17 BR-42, GT-9), replacing WF-05 redelivery's team decision 2026-12-02: a
 * failed delivery no longer puts the order ON_HOLD for {@code DELIVERY_FAILED} - not at the failure, not at the report,
 * not at the return receipt. The order follows its shipments - since P9 (GT-34) SHIPPED, or PARTIALLY_FULFILLED if it
 * was, never DELIVERY_FAILED - and the failure case alone holds later batches back ({@code OrderReleaseService.caseAwaitsSales}). A
 * DELIVERY_FAILED hold still read from a row written before is let go at the next shipment change, whatever waits for
 * Sales ({@code Order.deliveryFailureHoldUndone}, {@code OrderServiceImpl.followDeliveryFailureHold}).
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

    /**
     * {@code order} as the database still holds it when it was put ON_HOLD for DELIVERY_FAILED before P7c (from
     * PARTIALLY_FULFILLED, as the hold always recorded it) and V20270401001100 has not lifted it: rebuilt as
     * {@code OrderPersistenceMapper} rebuilds a row.
     */
    private static Order heldAsBefore(Order order, String heldFor) {
        Order read = new Order(order.id(), order.orderNumber(), order.customerId(), order.requestId(), order.lines(),
                OrderStatus.ON_HOLD, order.placedAt(), null, order.version());
        read.restoreRelease(order.warehouseId(), order.releasedAt(), order.releasedBy());
        read.restorePartialShipment(order.allowPartialShipment());
        read.restoreLifecycle(HoldReason.DELIVERY_FAILED, OrderStatus.PARTIALLY_FULFILLED, heldFor, order.shippedAt(),
                order.deliveredAt(), null, null, null, null);
        read.restoreShipments(order.shipments());
        return read;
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
        @DisplayName("every reason Sales decide: no hold at the failure - the order SHIPPED (P9, GT-34), the failure "
                + "waiting for Sales, nothing closed or settled")
        void noHoldAtTheFailure(DeliveryFailureReason reason) {
            Order order = bothHandedOver();
            order.recordShipmentDelivered(S1, day(1), STAFF);
            order.recordShipmentDeliveryFailed(S2, reason, reason == DeliveryFailureReason.OTHER ? "xe hỏng" : null,
                    day(1), STAFF);
            assertThat(order.status()).isEqualTo(OrderStatus.SHIPPED);
            assertThat(order.failedDeliveryAwaitsSales()).isTrue();
            order.pullTransitions();

            Optional<Order.HoldForDecision> hold = order.holdForFailedDelivery(day(1), STAFF);

            assertThat(hold).isEmpty();
            assertThat(order.status()).isEqualTo(OrderStatus.SHIPPED);
            assertThat(order.holdReason()).isNull();
            assertThat(order.statusBeforeHold()).isNull();
            assertThat(order.heldForDeliveryFailure()).isFalse();
            assertThat(order.deliveryFailureReason()).as("ck_order_delivery_failure: only a legacy DELIVERY_FAILED")
                    .isNull();
            OrderShipment s2 = shipment(order, S2);
            assertThat(s2.holdsUnits()).as("the units stay on the shipment until its receipt").isTrue();
            assertThat(s2.closedGoodsValue()).isNull();
            assertThat(shipment(order, S1).status()).as("what was delivered stays delivered")
                    .isEqualTo(com.stockflow.order.api.OrderShipmentStatus.DELIVERED);
            assertThat(order.pullTransitions()).as("nothing moved by the hold that is not").isEmpty();
        }

        @ParameterizedTest
        @EnumSource(value = DeliveryFailureReason.class, names = {"LOST", "DAMAGED"})
        @DisplayName("the carrier's own faults keep their path: no hold, nothing waits for Sales")
        void carrierFaultsKeepTheirPath(DeliveryFailureReason reason) {
            Order order = bothHandedOver();
            order.recordShipmentDeliveryFailed(S2, reason, null, day(1), STAFF);

            assertThat(order.failedDeliveryAwaitsSales()).isFalse();
            assertThat(order.holdForFailedDelivery(day(1), STAFF)).isEmpty();
            assertThat(order.status()).isNotEqualTo(OrderStatus.ON_HOLD);
        }

        @Test
        @DisplayName("another shipment still on its way: SHIPPED, not held, and it may still be delivered meanwhile - "
                + "then still SHIPPED (P9, GT-34; DELIVERY_FAILED before)")
        void anotherShipmentTravels() {
            Order order = bothHandedOver();
            order.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.CUSTOMER_ABSENT, null, day(1), STAFF);
            assertThat(order.status()).isEqualTo(OrderStatus.SHIPPED);

            assertThat(order.holdForFailedDelivery(day(1), STAFF)).isEmpty();
            order.recordShipmentDelivered(S1, day(2), STAFF);

            assertThat(order.status()).isEqualTo(OrderStatus.SHIPPED);
            assertThat(shipment(order, S1).status()).isEqualTo(com.stockflow.order.api.OrderShipmentStatus.DELIVERED);
            assertThat(order.failedDeliveryAwaitsSales()).as("S2 still waits").isTrue();
            assertThat(order.deliveryFailureHoldUndone()).as("no hold to let go").isFalse();
        }

        @Test
        @DisplayName("reported back and received: never held, the units owed again, the order PARTIALLY_FULFILLED")
        void receiptHoldsNothing() {
            Order order = bothHandedOver();
            order.recordShipmentDelivered(S1, day(1), STAFF);
            order.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.REFUSED, null, day(1), STAFF);
            order.recordShipmentReturned(S2, day(2), STAFF);
            assertThat(order.status()).as("17 §4.15 step 62: not RETURNED while Sales decide")
                    .isEqualTo(OrderStatus.SHIPPED);
            assertThat(order.holdForFailedDelivery(day(2), STAFF)).isEmpty();

            Order.HoldForDecision atReceipt = order.awaitDecisionOnReturn(S2, day(3), STAFF);

            assertThat(atReceipt).isEqualTo(Order.HoldForDecision.NONE);
            assertThat(order.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
            assertThat(order.holdReason()).isNull();
            assertThat(shipment(order, S2).owedAgain()).isTrue();
            assertThat(order.deliveryFailureHoldUndone()).isFalse();
        }

        @Test
        @DisplayName("delivered after all (the carrier's retry): nothing to lift, the order follows its shipments to "
                + "DELIVERED")
        void retryUndoesTheFailure() {
            Order order = bothHandedOver();
            order.recordShipmentDelivered(S1, day(1), STAFF);
            order.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.CUSTOMER_ABSENT, null, day(1), STAFF);
            assertThat(order.holdForFailedDelivery(day(1), STAFF)).isEmpty();

            order.recordShipmentDelivered(S2, day(2), STAFF);

            assertThat(order.status()).isEqualTo(OrderStatus.DELIVERED);
            assertThat(order.holdReason()).isNull();
            assertThat(order.deliveryFailureHoldUndone()).isFalse();
        }

        @Test
        @DisplayName("a hold of another reason in force stays as it is: nothing superseded")
        void anotherHoldStays() {
            Order order = OrderFixtures.released();
            order.decidePartialShipment(true);
            order.startPicking(STAFF, NOW);
            order.recordHandover(new ShipmentHandover(S1, List.of(new ShipmentHandover.Line(
                    order.lines().get(0).id(), 10)), NOW, STAFF));
            assertThat(order.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
            order.putOnHold(HoldReason.ADDRESS, "khách đổi địa chỉ", STAFF, NOW);
            order.recordShipmentDeliveryFailed(S1, DeliveryFailureReason.WRONG_ADDRESS, null, day(1), STAFF);

            assertThat(order.holdForFailedDelivery(day(1), STAFF)).isEmpty();
            assertThat(order.status()).isEqualTo(OrderStatus.ON_HOLD);
            assertThat(order.holdReason()).isEqualTo(HoldReason.ADDRESS);
            assertThat(order.holdNote()).isEqualTo("khách đổi địa chỉ");
            assertThat(order.statusBeforeHold()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        }

        @Test
        @DisplayName("a delivery corrected to a failure (the carrier reported it wrongly): back to SHIPPED, not held")
        void correctedToFailureIsNotHeld() {
            Order order = bothHandedOver();
            order.recordShipmentDelivered(S1, day(1), STAFF);
            order.recordShipmentDelivered(S2, day(1), STAFF);
            order.correctShipmentToFailed(S2, DeliveryFailureReason.CUSTOMER_ABSENT, null, day(2), STAFF);
            assertThat(order.canAwaitDecision()).isTrue();

            assertThat(order.holdForFailedDelivery(day(2), STAFF)).isEmpty();
            assertThat(order.status()).isEqualTo(OrderStatus.SHIPPED);
        }

        @Test
        @DisplayName("an old DELIVERY_FAILED hold still read is let go even while its failure waits for Sales: back "
                + "to PARTIALLY_FULFILLED, where its shipments leave it (P9, GT-34: no DELIVERY_FAILED)")
        void anOldHoldIsLetGoWhileTheFailureWaits() {
            Order failed = bothHandedOver();
            failed.recordShipmentDelivered(S1, day(1), STAFF);
            failed.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.REFUSED, null, day(1), STAFF);
            Order order = heldAsBefore(failed, "REFUSED");
            assertThat(order.heldForDeliveryFailure()).isTrue();
            assertThat(order.failedDeliveryAwaitsSales()).isTrue();

            assertThat(order.deliveryFailureHoldUndone()).as("P7c: whatever waits for Sales").isTrue();
            order.liftUndoneDeliveryFailure(OrderServiceImpl.FAILURE_UNDONE_NOTE, null, day(2));

            assertThat(order.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
            assertThat(order.holdReason()).isNull();
            assertThat(order.statusBeforeHold()).isNull();
            assertThat(order.holdNote()).isNull();
            assertThat(order.pullTransitions()).extracting(t -> t.to())
                    .containsExactly(OrderStatus.PARTIALLY_FULFILLED);
        }

        @Test
        @DisplayName("an old hold whose goods were received back (units owed again) is let go to PARTIALLY_FULFILLED")
        void anOldHoldAfterTheReceiptIsLetGo() {
            Order received = bothHandedOver();
            received.recordShipmentDelivered(S1, day(1), STAFF);
            received.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.REFUSED, null, day(1), STAFF);
            received.recordShipmentReturned(S2, day(2), STAFF);
            received.awaitDecisionOnReturn(S2, day(3), STAFF);
            Order order = heldAsBefore(received, "REFUSED");

            assertThat(order.deliveryFailureHoldUndone()).isTrue();
            order.liftUndoneDeliveryFailure(OrderServiceImpl.FAILURE_UNDONE_NOTE, null, day(4));

            assertThat(order.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
            assertThat(order.heldForDeliveryFailure()).isFalse();
            assertThat(order.owesUnitsOf(S2)).isTrue();
        }

        @Test
        @DisplayName("resolveHold still refuses an old DELIVERY_FAILED hold: the system lets it go, nobody by hand")
        void anOldHoldIsNotResolvedByHand() {
            Order failed = bothHandedOver();
            failed.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.REFUSED, null, day(1), STAFF);
            Order order = heldAsBefore(failed, "REFUSED");

            assertThat(OrderFixtures.codeOf(() -> order.resolveHold("gỡ", STAFF, day(2))))
                    .isEqualTo(com.stockflow.common.error.ErrorCode.ORDER_DELIVERY_FAILURE_USE_DECISION);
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
        @DisplayName("scenario 1: CUSTOMER_ABSENT recorded with the other shipment still out -> SHIPPED, not held, no "
                + "hold row written")
        void customerAbsentHoldsNothing() {
            Order order = loaded(bothHandedOver());

            OrderSummary summary = service.recordShipmentDeliveryFailed(order.id().value(), S2,
                    DeliveryFailureReason.CUSTOMER_ABSENT, null, day(1), STAFF);

            assertThat(summary.status()).isEqualTo(OrderStatus.SHIPPED);
            assertThat(order.heldForDeliveryFailure()).isFalse();
            verify(holds, never()).save(any());
        }

        @Test
        @DisplayName("scenario 2: the last shipment out fails for OTHER (a truck carrier's report) -> still SHIPPED "
                + "(P9, GT-34), not held")
        void otherReasonIsDeliveryFailed() {
            Order order = loaded(bothHandedOver());
            service.recordShipmentDelivered(order.id().value(), S1, day(1), STAFF);

            OrderSummary summary = service.recordShipmentDeliveryFailed(order.id().value(), S2,
                    DeliveryFailureReason.OTHER, "xe tải báo hoàn", day(1), null);

            assertThat(summary.status()).isEqualTo(OrderStatus.SHIPPED);
            verify(holds, never()).save(any());
        }

        @Test
        @DisplayName("a carrier's LOST is not held either: it keeps the old settlement path")
        void lostIsNotHeld() {
            Order order = loaded(bothHandedOver());

            OrderSummary summary = service.recordShipmentDeliveryFailed(order.id().value(), S2,
                    DeliveryFailureReason.LOST, null, day(1), STAFF);

            assertThat(summary.status()).isNotEqualTo(OrderStatus.ON_HOLD);
            verify(holds, never()).save(any());
        }

        @Test
        @DisplayName("reported back after the failure: SHIPPED (P9), no hold row, its case opened at the report")
        void returnedHoldsNothing() {
            Order order = loaded(bothHandedOver());
            service.recordShipmentDelivered(order.id().value(), S1, day(1), STAFF);
            service.recordShipmentDeliveryFailed(order.id().value(), S2, DeliveryFailureReason.REFUSED, null, day(1),
                    STAFF);

            OrderSummary summary = service.recordShipmentReturned(order.id().value(), S2, day(2), STAFF);

            assertThat(summary.status()).isEqualTo(OrderStatus.SHIPPED);
            verify(holds, never()).save(any());
            verify(cases).save(any());
        }

        @Test
        @DisplayName("an old DELIVERY_FAILED hold read at the next shipment change - the report, a case OPEN - is let "
                + "go: the order follows its shipments - PARTIALLY_FULFILLED, as it was held from (P9) - and its open "
                + "hold row is resolved")
        void anOldHoldIsLetGoAtTheNextChange() {
            Order failed = bothHandedOver();
            failed.recordShipmentDelivered(S1, day(1), STAFF);
            failed.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.REFUSED, null, day(1), STAFF);
            Order order = loaded(heldAsBefore(failed, "REFUSED"));
            OrderHoldJpaEntity row = new OrderHoldJpaEntity(UUID.randomUUID(), order.id().value(), "DELIVERY_FAILED",
                    day(1), "REFUSED", STAFF);
            when(holds.findByOrderIdAndResolvedAtIsNullOrderByRaisedAtDesc(order.id().value()))
                    .thenReturn(List.of(row));
            com.stockflow.order.internal.domain.DeliveryFailureCase open =
                    com.stockflow.order.internal.domain.DeliveryFailureCase.openAtReport(UUID.randomUUID(),
                            order.id().value(), S2, null, UUID.randomUUID(), DeliveryFailureReason.REFUSED, null,
                            shipment(order, S2).quantities(), day(1));
            when(cases.ofOrder(order.id().value())).thenReturn(List.of(open));

            OrderSummary summary = service.recordShipmentReturned(order.id().value(), S2, day(2), STAFF);

            assertThat(summary.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
            assertThat(order.heldForDeliveryFailure()).isFalse();
            assertThat(order.holdReason()).isNull();
            assertThat(row.getResolvedAt()).isEqualTo(day(2));
            verify(holds).save(row);
        }

        @Test
        @DisplayName("delivered after all: nothing was held, and the order is DELIVERED")
        void deliveredAfterAll() {
            Order order = loaded(bothHandedOver());
            service.recordShipmentDelivered(order.id().value(), S1, day(1), STAFF);
            service.recordShipmentDeliveryFailed(order.id().value(), S2, DeliveryFailureReason.CUSTOMER_ABSENT, null,
                    day(1), STAFF);
            assertThat(order.status()).isEqualTo(OrderStatus.SHIPPED);
            when(cases.ofOrder(order.id().value())).thenReturn(List.of());

            OrderSummary summary = service.recordShipmentDelivered(order.id().value(), S2, day(2), STAFF);

            assertThat(summary.status()).isEqualTo(OrderStatus.DELIVERED);
            verify(holds, never()).save(any());
        }
    }
}
