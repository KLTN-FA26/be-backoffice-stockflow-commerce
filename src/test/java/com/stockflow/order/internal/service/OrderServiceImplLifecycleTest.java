package com.stockflow.order.internal.service;

import com.stockflow.common.error.ErrorCode;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.design.api.DesignService;
import com.stockflow.inventory.api.InventoryService;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.HoldReason;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.ShipmentHandover;
import com.stockflow.order.internal.domain.CancellationRequest;
import com.stockflow.order.internal.domain.CancellationRequestRepository;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.entity.OrderHoldJpaEntity;
import com.stockflow.order.internal.repository.OrderHoldJpaRepository;
import com.stockflow.order.internal.repository.OrderSearchRepository;
import com.stockflow.payment.api.PaymentService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.stockflow.order.internal.service.OrderFixtures.NOW;
import static com.stockflow.order.internal.service.OrderFixtures.STAFF;
import static com.stockflow.order.internal.service.OrderFixtures.codeOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The warehouse, carrier and coordinator steps of an order as {@link OrderServiceImpl} drives them (kltn-docs 09 §4,
 * 17 §4, §5): each step locks the order, asks the aggregate, saves and announces only when something changed, and a
 * repeated step answers with the order as it is.
 */
class OrderServiceImplLifecycleTest {

    private final OrderRepository repository = mock(OrderRepository.class);
    private final InventoryService inventory = mock(InventoryService.class);
    private final OrderEventPublisher events = mock(OrderEventPublisher.class);
    private final OrderHoldJpaRepository holds = mock(OrderHoldJpaRepository.class);
    private final CancellationRequestRepository requests = mock(CancellationRequestRepository.class);
    private final PaymentService paymentService = mock(PaymentService.class);
    private final com.stockflow.order.internal.repository.OrderRemainderClosureJpaRepository closures =
            mock(com.stockflow.order.internal.repository.OrderRemainderClosureJpaRepository.class);
    private final OrderServiceImpl service = new OrderServiceImpl(repository, mock(OrderSearchRepository.class),
            inventory, events, Clock.fixed(NOW, ZoneOffset.UTC), mock(DesignService.class), holds,
            mock(CustomerService.class),
            requests, paymentService, org.mockito.Mockito.mock(com.stockflow.product.api.CustomerSkus.class), org.mockito.Mockito.mock(com.stockflow.order.internal.domain.SalesContractRepository.class), org.mockito.Mockito.mock(com.stockflow.order.internal.service.DeliveryBatchService.class), org.mockito.Mockito.mock(com.stockflow.order.internal.domain.DeliveryBatchRecords.class), org.mockito.Mockito.mock(com.stockflow.order.internal.domain.DeliveryFailureCases.class), org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class), closures);

    {
        // Without installments an order owes nothing in the system (4B-10).
        when(paymentService.installmentStanding(any())).thenAnswer(call -> com.stockflow.payment.api.InstallmentStanding
                .none(call.getArgument(0)));
    }

    private Order loaded(Order order) {
        when(repository.findByIdForUpdate(order.id())).thenReturn(Optional.of(order));
        when(repository.findById(order.id())).thenReturn(Optional.of(order));
        when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
        return order;
    }

    private static UUID cups(Order order) {
        return order.lines().get(0).id();
    }

    private static UUID lids(Order order) {
        return order.lines().get(1).id();
    }

    @Test
    @DisplayName("picking starts once: the first call moves the order and saves, the second answers with it unchanged")
    void pickingIsIdempotent() {
        Order order = loaded(OrderFixtures.released());

        OrderSummary first = service.startPicking(order.id().value(), STAFF);
        OrderSummary second = service.startPicking(order.id().value(), STAFF);

        assertThat(first.status()).isEqualTo(OrderStatus.PICKING);
        assertThat(second.status()).isEqualTo(OrderStatus.PICKING);
        verify(repository, org.mockito.Mockito.times(1)).save(order);
        verify(events, org.mockito.Mockito.times(1)).publishEventsOf(order);
    }

    @Test
    @DisplayName("the summary carries the lines, totals and lifecycle of the saved order")
    void summaryReflectsTheOrder() {
        Order order = loaded(OrderFixtures.released());

        OrderSummary summary = service.markPacked(order.id().value(), STAFF);

        assertThat(summary.status()).isEqualTo(OrderStatus.PACKED);
        assertThat(summary.orderNumber()).isEqualTo(order.orderNumber().value());
        assertThat(summary.total().amount()).isEqualByComparingTo("1100000");
        assertThat(summary.lines()).extracting(OrderSummary.LineSummary::sku).containsExactly("CUP-12OZ", "LID-90");
        assertThat(summary.warehouseId()).isEqualTo(OrderFixtures.WAREHOUSE);
        assertThat(summary.lifecycle().packedAt()).isEqualTo(NOW);
        assertThat(summary.cancellation()).as("only a cancelled order has a cancellation block").isNull();
    }

    @Test
    @DisplayName("an unknown order is NOT_FOUND on every locked step")
    void unknownOrder() {
        when(repository.findByIdForUpdate(any())).thenReturn(Optional.empty());
        UUID id = UUID.randomUUID();

        assertThat(codeOf(() -> service.startPicking(id, STAFF))).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(codeOf(() -> service.markPacked(id, STAFF))).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(codeOf(() -> service.recordDelivery(id, STAFF))).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(codeOf(() -> service.putOnHold(id, HoldReason.ADDRESS, "x", STAFF))).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(codeOf(() -> service.resolveHold(id, "x", STAFF))).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(codeOf(() -> service.recordPacked(id))).isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    @DisplayName("P7c: of a delivery with exceptions a line counts the cartons received as delivered, and a carton a "
            + "make-up carries again as shipped once - never more than was ordered")
    void aShortDeliveryCountsWhatWasReceived() {
        Order order = OrderFixtures.released();
        order.decidePartialShipment(true);
        order.startPicking(STAFF, NOW);
        order.markPacked(NOW, STAFF);
        UUID first = UUID.randomUUID();
        order.recordHandover(new ShipmentHandover(first, List.of(new ShipmentHandover.Line(cups(order), 10)), NOW,
                STAFF));
        assertThat(cupsProgress(order)).containsExactly(10, 0);

        order.recordShipmentDeliveredWithExceptions(first, 8, java.util.Map.of(cups(order), 8),
                java.time.LocalDate.of(2026, 10, 28), NOW, STAFF);
        assertThat(cupsProgress(order)).as("two missing, not settled yet").containsExactly(10, 8);

        order.makeUpShortfall(first, java.util.Map.of(cups(order), 2), NOW, STAFF);
        assertThat(cupsProgress(order)).as("the two are owed again").containsExactly(8, 8);

        UUID makeUp = UUID.randomUUID();
        order.recordHandover(new ShipmentHandover(makeUp, List.of(new ShipmentHandover.Line(cups(order), 2)), NOW,
                STAFF));
        assertThat(cupsProgress(order)).containsExactly(10, 8);
        order.recordShipmentDelivered(makeUp, NOW, STAFF);
        assertThat(cupsProgress(order)).containsExactly(10, 10);
    }

    /** Units of the cups shipped and delivered, as the order's summary tells them. */
    private static List<Integer> cupsProgress(Order order) {
        return OrderServiceImpl.lifecycleOf(order).lines().stream().filter(line -> line.lineId().equals(cups(order)))
                .findFirst().map(line -> List.of(line.shippedQuantity(), line.deliveredQuantity())).orElseThrow();
    }

    @Test
    @DisplayName("a delivery is recorded once; a second report for the same order changes nothing (09 §4.3)")
    void deliveryIsIdempotent() {
        Order order = OrderFixtures.released();
        order.markPacked(NOW, STAFF);
        order.markShipped(NOW, STAFF);
        loaded(order);

        assertThat(service.recordDelivery(order.id().value(), STAFF).status()).isEqualTo(OrderStatus.DELIVERED);
        assertThat(service.recordDelivery(order.id().value(), STAFF).status()).isEqualTo(OrderStatus.DELIVERED);

        verify(repository, org.mockito.Mockito.times(1)).save(order);
        assertThat(order.deliveredAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("a failed delivery needs a note for OTHER (VALIDATION_FAILED); the order stays SHIPPED and nothing is "
            + "written (P9, GT-34)")
    void deliveryFailure() {
        Order order = OrderFixtures.released();
        order.markPacked(NOW, STAFF);
        order.markShipped(NOW, STAFF);
        loaded(order);

        assertThat(codeOf(() -> service.recordDeliveryFailure(order.id().value(), DeliveryFailureReason.OTHER, " ",
                STAFF))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(service.recordDeliveryFailure(order.id().value(), DeliveryFailureReason.CUSTOMER_ABSENT, null, STAFF)
                .status()).isEqualTo(OrderStatus.SHIPPED);
        service.recordDeliveryFailure(order.id().value(), DeliveryFailureReason.CUSTOMER_ABSENT, null, STAFF);

        verify(repository, org.mockito.Mockito.never()).save(order);
    }

    @Test
    @DisplayName("goods that came back from a failed delivery put the order in RETURNED, once")
    void returnedToOrigin() {
        Order order = OrderFixtures.released();
        order.markPacked(NOW, STAFF);
        order.markShipped(NOW, STAFF);
        order.markDeliveryFailed(DeliveryFailureReason.CUSTOMER_ABSENT, null, NOW, STAFF);
        loaded(order);

        assertThat(service.recordReturnedToOrigin(order.id().value(), STAFF).status()).isEqualTo(OrderStatus.RETURNED);
        service.recordReturnedToOrigin(order.id().value(), STAFF);

        verify(repository, org.mockito.Mockito.times(1)).save(order);
    }

    @Test
    @DisplayName("putting an order on hold saves a hold row with the reason, note and who; resolving closes that row")
    void holdAndResolve() {
        Order order = loaded(OrderFixtures.released());

        service.putOnHold(order.id().value(), HoldReason.ADDRESS, "dented cartons", STAFF);

        assertThat(order.status()).isEqualTo(OrderStatus.ON_HOLD);
        ArgumentCaptor<OrderHoldJpaEntity> row = ArgumentCaptor.forClass(OrderHoldJpaEntity.class);
        verify(holds).save(row.capture());
        assertThat(row.getValue().getReason()).isEqualTo("ADDRESS");
        assertThat(row.getValue().getNote()).isEqualTo("dented cartons");
        assertThat(row.getValue().getRaisedBy()).isEqualTo(STAFF);
        assertThat(row.getValue().getRaisedAt()).isEqualTo(NOW);

        when(holds.findFirstByOrderIdAndResolvedAtIsNullAndSuspendedAtIsNullOrderByRaisedAtDesc(order.id().value()))
                .thenReturn(Optional.of(row.getValue()));
        OrderSummary resolved = service.resolveHold(order.id().value(), "  replaced  ", STAFF);

        assertThat(resolved.status()).isEqualTo(OrderStatus.READY_TO_FULFILL);
        assertThat(row.getValue().getResolvedAt()).isEqualTo(NOW);
        verify(holds).saveAndFlush(row.getValue());
    }

    @Test
    @DisplayName("a hold for OTHER must say why, and an order not on hold cannot be resolved (ORDER_NOT_ON_HOLD)")
    void holdGuards() {
        Order order = loaded(OrderFixtures.released());

        assertThat(codeOf(() -> service.putOnHold(order.id().value(), HoldReason.OTHER, null, STAFF)))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(codeOf(() -> service.resolveHold(order.id().value(), "x", STAFF)))
                .isEqualTo(ErrorCode.ORDER_NOT_ON_HOLD);
        verify(holds, never()).save(any());
    }

    @Test
    @DisplayName("a locked read answers with the order's status, or empty")
    void lockedReads() {
        Order order = loaded(OrderFixtures.released());

        assertThat(service.lockedStatus(order.id().value())).contains(OrderStatus.READY_TO_FULFILL);
        assertThat(service.lockedStatus(UUID.randomUUID())).isEmpty();
    }

    @Test
    @DisplayName("LC-HUY: a package completed leaves a pending cancellation request open - a packed order no truck has loaded is still cancelled")
    void packedLeavesThePendingRequestOpen() {
        Order order = loaded(OrderFixtures.released());
        CancellationRequest pending = CancellationRequest.open(order.id().value(), UUID.randomUUID(),
                CancellationReasonCode.CUSTOMER_REQUEST, null, NOW);
        when(requests.findPending(order.id().value())).thenReturn(Optional.of(pending));

        service.recordPacked(order.id().value());

        assertThat(order.packedAt()).isEqualTo(NOW);
        verify(requests, never()).save(any());
        assertThat(pending.decisionNote()).isNull();
    }

    @Test
    @DisplayName("LC-KHOP-0212: the first label no longer locks the order nor closes a pending cancellation request")
    void theFirstLabelDoesNotLockTheOrder() {
        Order order = loaded(OrderFixtures.released());
        CancellationRequest pending = CancellationRequest.open(order.id().value(), UUID.randomUUID(),
                CancellationReasonCode.CUSTOMER_REQUEST, null, NOW);
        when(requests.findPending(order.id().value())).thenReturn(Optional.of(pending));

        service.recordFirstLabel(order.id().value());

        verify(requests, never()).save(any());
        assertThat(pending.decisionNote()).isNull();
    }

    @Test
    @DisplayName("LC-HUY: the first carton on a truck closes a pending cancellation request: it can no longer be decided")
    void loadingStartedClosesThePendingRequest() {
        Order order = loaded(OrderFixtures.released());
        order.markPacked(NOW, OrderFixtures.STAFF);
        CancellationRequest pending = CancellationRequest.open(order.id().value(), UUID.randomUUID(),
                CancellationReasonCode.CUSTOMER_REQUEST, null, NOW);
        when(requests.findPending(order.id().value())).thenReturn(Optional.of(pending));

        service.recordLoadingStarted(order.id().value());
        service.recordLoadingStarted(order.id().value());

        assertThat(order.loadingStartedAt()).isEqualTo(NOW);
        verify(requests, org.mockito.Mockito.times(1)).save(pending);
        assertThat(pending.decisionNote()).contains("on a truck").contains("can no longer be cancelled");
        // CHAT-HOP-DONG D11.1 (F13): the expiry is said, once, for whoever follows the request (the chat's card).
        org.mockito.ArgumentCaptor<Object> said = org.mockito.ArgumentCaptor.forClass(Object.class);
        verify(events, org.mockito.Mockito.atLeastOnce()).publish(said.capture());
        assertThat(said.getAllValues()).filteredOn(com.stockflow.contracts.OrderCancellationRequestDecided.class::isInstance)
                .singleElement().satisfies(event -> {
                    var decided = (com.stockflow.contracts.OrderCancellationRequestDecided) event;
                    assertThat(decided.requestId()).isEqualTo(pending.id());
                    assertThat(decided.outcome()).isEqualTo("EXPIRED");
                    assertThat(decided.customerId()).isEqualTo(order.customerId());
                });
    }

    @Test
    @DisplayName("a label on an unknown order is NOT_FOUND, on a cancelled one ORDER_CANCELLED, and neither saves anything")
    void aLabelNeedsAnOrderThatCanBeLabelled() {
        when(repository.findByIdForUpdate(any())).thenReturn(Optional.empty());
        assertThat(codeOf(() -> service.recordFirstLabel(UUID.randomUUID()))).isEqualTo(ErrorCode.NOT_FOUND);

        Order cancelled = loaded(OrderFixtures.released());
        cancelled.cancel(CancellationReasonCode.OUT_OF_STOCK, null, null, STAFF, NOW);
        assertThat(codeOf(() -> service.recordFirstLabel(cancelled.id().value()))).isEqualTo(ErrorCode.ORDER_CANCELLED);
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("a partial handover moves the order to PARTIALLY_FULFILLED and the rest can be closed, freeing its holds")
    void closingTheRestReleasesTheHoldsOfTheClosedUnits() {
        Order order = OrderFixtures.released();
        order.decidePartialShipment(true);
        order.startPicking(STAFF, NOW);
        loaded(order);
        UUID shipment = UUID.randomUUID();
        List<UUID> lidHolds = order.lines().get(1).reservationIds();

        OrderSummary after = service.recordHandover(order.id().value(), new ShipmentHandover(shipment,
                List.of(new ShipmentHandover.Line(cups(order), 10)), NOW, STAFF));
        assertThat(after.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);

        OrderSummary closed = service.closeRemainder(order.id().value(), CancellationReasonCode.OUT_OF_STOCK, "no lids",
                STAFF);

        assertThat(closed.lifecycle().lines()).extracting(OrderSummary.LineProgress::cancelledQuantity)
                .containsExactly(0, 5);
        lidHolds.forEach(hold -> verify(inventory).release(hold, "ORDER_CANCELLED"));
        assertThat(lids(order)).isNotNull();
        // WF4-CLOSE-HIST-SCHEMA: the closure is one row of its own, with the reason, the note, who and when.
        ArgumentCaptor<com.stockflow.order.internal.entity.OrderRemainderClosureJpaEntity> row =
                ArgumentCaptor.forClass(com.stockflow.order.internal.entity.OrderRemainderClosureJpaEntity.class);
        verify(closures).save(row.capture());
        assertThat(row.getValue().getOrderId()).isEqualTo(order.id().value());
        assertThat(row.getValue().getClosureId()).isEqualTo(order.lastClosureId());
        assertThat(row.getValue().getReasonCode()).isEqualTo("OUT_OF_STOCK");
        assertThat(row.getValue().getNote()).isEqualTo("no lids");
        assertThat(row.getValue().getClosedBy()).isEqualTo(STAFF);
        assertThat(row.getValue().getClosedAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("the order's closures are read oldest first as the API's entries, reason code and note kept")
    void remainderClosuresAreRead() {
        UUID orderId = UUID.randomUUID();
        when(closures.findByOrderIdOrderByClosedAtAscIdAsc(orderId)).thenReturn(List.of(
                new com.stockflow.order.internal.entity.OrderRemainderClosureJpaEntity(UUID.randomUUID(), orderId,
                        UUID.randomUUID(), "OTHER", "  customer moved  ", STAFF, NOW)));

        assertThat(service.remainderClosures(orderId)).containsExactly(new com.stockflow.order.api.RemainderClosure(
                CancellationReasonCode.OTHER, "customer moved", STAFF, NOW));
    }

    @Test
    @DisplayName("closing the rest of an order that is not partly fulfilled is refused, nothing released")
    void closingTheRestNeedsAPartlyFulfilledOrder() {
        Order order = loaded(OrderFixtures.released());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.closeRemainder(order.id().value(),
                CancellationReasonCode.OUT_OF_STOCK, null, STAFF)).isInstanceOf(
                com.stockflow.order.internal.domain.InvalidOrderTransitionException.class);
        verify(inventory, never()).release(any(), anyString());
        verify(closures, never()).save(any());
    }

    @Test
    @DisplayName("the hold states of no orders is an empty answer without asking the repository for anything")
    void holdStatesOfNothing() {
        when(repository.holdStates(any())).thenReturn(List.of());

        assertThat(service.holdStates(null)).isEmpty();
        assertThat(service.holdStates(List.of())).isEmpty();
    }
}
