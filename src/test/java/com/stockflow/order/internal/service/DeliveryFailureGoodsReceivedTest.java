package com.stockflow.order.internal.service;

import com.stockflow.contracts.ReturnedGoodsReceived;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.ShipmentHandover;
import com.stockflow.order.internal.domain.DeliveryFailureCase;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.OrderShipment;
import com.stockflow.order.internal.domain.SettlementCandidates;
import com.stockflow.payment.api.PaymentService;
import com.stockflow.payment.api.SettleShipmentReturnCommand;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.stockflow.order.internal.service.OrderFixtures.NOW;
import static com.stockflow.order.internal.service.OrderFixtures.STAFF;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WF-05 Q-7 (BE-14, BE-32, L-I8), BE-13, BE-16, BE-20 on {@link DeliveryFailureService#goodsReceived}: the return
 * receipt of a shipment the carrier brought back for LOST or DAMAGED closes its units and has payment settle them once,
 * dated by the transaction clock; a later receipt of the same shipment adds its cartons and closes nothing; an order
 * from before RTM-RETURNED still owing the units gets an OPEN case and nothing is closed; cartons carry the units
 * counted. Redelivery spec R1 (r2): any other reason, or none, waits for Sales - units owed again, nothing settled,
 * the case OPEN - and Sales' termination records the cause they found (A1 decides the shipping fee). P7c (owner
 * 12/12/2026, 17 BR-42, GT-9): the order is not put on hold for it - it follows its shipments (PARTIALLY_FULFILLED with
 * the units owed again), the case alone holding later batches back; a termination closes the rest as not held.
 */
class DeliveryFailureGoodsReceivedTest {

    private static final UUID S1 = UUID.randomUUID();
    private static final UUID S2 = UUID.randomUUID();
    private static final Instant CLOCK = NOW.plus(Duration.ofDays(5)).plusSeconds(77);

    private final OrderRepository orders = mock(OrderRepository.class);
    private final DeliveryFailureCases cases = mock(DeliveryFailureCases.class);
    private final OrderServiceImpl orderService = mock(OrderServiceImpl.class);
    private final PaymentService payments = mock(PaymentService.class);
    private final org.springframework.context.ApplicationEventPublisher publisher =
            mock(org.springframework.context.ApplicationEventPublisher.class);
    private final DeliveryFailureService service = new DeliveryFailureService(orders, cases, orderService,
            mock(ShippingWarehouseService.class), payments, mock(OrderEventPublisher.class),
            publisher, mock(SettlementCandidates.class),
            new FailedDeliveryReplyDays(mock(com.stockflow.order.internal.domain.SalesContractRepository.class), new ContractProperties(2, 5, 6, 8)),
            mock(DeliveryBatchService.class), mock(com.stockflow.order.internal.domain.TaxRates.class),
            Clock.fixed(CLOCK, ZoneOffset.UTC));

    {
        when(cases.save(any())).thenAnswer(call -> call.getArgument(0));
        when(cases.findByShipment(any())).thenReturn(Optional.empty());
        when(payments.refundProgress(any())).thenReturn(com.stockflow.payment.api.RefundProgress.NONE);
        when(payments.installmentStanding(any())).thenAnswer(call ->
                com.stockflow.payment.api.InstallmentStanding.none(call.getArgument(0)));
    }

    private static Instant day(int days) {
        return NOW.plus(Duration.ofDays(days));
    }

    /** S1 (cups) delivered, S2 (lids) failed for DAMAGED - the carrier's - and reported back by the carrier. */
    private Order partlyReturned() {
        return partlyReturned(DeliveryFailureReason.DAMAGED);
    }

    /** S1 (cups) delivered, S2 (lids) failed for {@code reason} (none: reported back straight) and reported back. */
    private Order partlyReturned(DeliveryFailureReason reason) {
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
        when(orders.findByIdForUpdate(order.id())).thenReturn(Optional.of(order));
        when(orders.findById(order.id())).thenReturn(Optional.of(order));
        return order;
    }

    private static ReturnedGoodsReceived receipt(Order order, UUID receiptId, ReturnedGoodsReceived.Carton... cartons) {
        return new ReturnedGoodsReceived(receiptId, "RR-" + receiptId.toString().substring(0, 4), UUID.randomUUID(),
                order.id().value(), order.orderNumber().value(), order.customerId(), S2, null, "Q-01",
                List.of(cartons), STAFF, day(4), List.of(), List.of());
    }

    @Test
    @DisplayName("the first receipt closes the shipment's units and settles them once, dated by the clock, goods back "
            + "as of the receipt; its case records the counted units and is closed by the system")
    void firstReceiptClosesAndSettles() {
        Order order = partlyReturned();

        service.goodsReceived(receipt(order, UUID.randomUUID(),
                new ReturnedGoodsReceived.Carton("LPN-1", "LID-90", "L1", 5, "dented", 3, false)));

        ArgumentCaptor<Order.ShipmentClosure> closure = ArgumentCaptor.forClass(Order.ShipmentClosure.class);
        verify(orderService).settleShipmentClosure(eq(order), closure.capture(),
                eq(SettleShipmentReturnCommand.Cause.CARRIER_RETURN), any(), eq(STAFF), eq(CLOCK));
        assertThat(closure.getValue().goodsBackAt()).isEqualTo(day(4));
        assertThat(closure.getValue().goodsValue()).isEqualByComparingTo("100000");
        verify(orderService).saveClosed(order);
        assertThat(order.lines().get(1).cancelledQuantity()).isEqualTo(5);
        assertThat(order.deliveredInFullAt()).contains(day(4));
        assertThat(order.status()).as("nothing made refundable: never \"Hoàn một phần\" at 0 (BE-45, audit r2 M-6)")
                .isEqualTo(com.stockflow.order.api.OrderStatus.PARTIALLY_FULFILLED);

        ArgumentCaptor<DeliveryFailureCase> saved = ArgumentCaptor.forClass(DeliveryFailureCase.class);
        verify(cases, org.mockito.Mockito.times(2)).save(saved.capture());
        DeliveryFailureCase failure = saved.getAllValues().getLast();
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.CANCELLED);
        assertThat(failure.decisionNote()).isEqualTo(DeliveryFailureService.systemClosureNote());
        assertThat(failure.cartons()).singleElement().satisfies(carton -> {
            assertThat(carton.quantity()).as("counted, not the label").isEqualTo(3);
            assertThat(carton.condition()).isEqualTo("NOT_STOCKED: dented");
        });
    }

    @Test
    @DisplayName("2026-12-03: a carton the warehouse sent into quarantine is recorded on the case as QUARANTINED - in "
            + "stock, but not waiting at the dispatch area to be delivered again")
    void aQuarantinedCartonIsRecordedSo() {
        Order order = partlyReturned();

        service.goodsReceived(receipt(order, UUID.randomUUID(),
                new ReturnedGoodsReceived.Carton("LPN-2", "LID-90", "L1", 5, "dented", null, true, true)));

        ArgumentCaptor<DeliveryFailureCase> saved = ArgumentCaptor.forClass(DeliveryFailureCase.class);
        verify(cases, org.mockito.Mockito.atLeastOnce()).save(saved.capture());
        assertThat(saved.getAllValues().getLast().cartons()).singleElement().satisfies(carton -> {
            assertThat(carton.condition()).isEqualTo("QUARANTINED: dented");
            assertThat(carton.restocked()).as("in stock, in quarantine").isTrue();
        });
    }

    @Test
    @DisplayName("more of the same line still to ship (a later batch) does not make a carrier's return legacy: the "
            + "receipt closes the shipment's units")
    void sameLineStillToShip() {
        Order order = OrderFixtures.released();
        order.decidePartialShipment(true);
        order.startPicking(STAFF, NOW);
        order.recordHandover(new ShipmentHandover(S2, List.of(new ShipmentHandover.Line(order.lines().get(0).id(), 6)),
                NOW, STAFF));
        order.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.DAMAGED, null, day(1), STAFF);
        order.recordShipmentReturned(S2, day(2), STAFF);
        when(orders.findByIdForUpdate(order.id())).thenReturn(Optional.of(order));
        assertThat(order.unshippedUnits(order.lines().get(0).id())).as("4 cups still to ship").isEqualTo(4);

        service.goodsReceived(receipt(order, UUID.randomUUID(),
                new ReturnedGoodsReceived.Carton("LPN-1", "CUP-12OZ", "L1", 6, null)));

        verify(orderService).settleShipmentClosure(eq(order), any(),
                eq(SettleShipmentReturnCommand.Cause.CARRIER_RETURN), any(), eq(STAFF), eq(CLOCK));
        assertThat(order.lines().get(0).cancelledQuantity()).isEqualTo(6);
    }

    @Test
    @DisplayName("BE-13: a later receipt of the same shipment adds its cartons to the case and closes nothing")
    void laterReceiptAppends() {
        Order order = partlyReturned();
        order.closeReturnedShipment(S2, day(3), day(3), STAFF);
        DeliveryFailureCase existing = mock(DeliveryFailureCase.class);
        UUID caseId = UUID.randomUUID();
        when(existing.id()).thenReturn(caseId);
        when(cases.findByShipment(S2)).thenReturn(Optional.of(existing));
        when(cases.appendCartons(eq(caseId), anyList())).thenReturn(1);

        service.goodsReceived(receipt(order, UUID.randomUUID(),
                new ReturnedGoodsReceived.Carton("LPN-2", "LID-90", "L1", 5, null)));

        verify(cases).appendCartons(eq(caseId), anyList());
        verify(orderService, never()).settleShipmentClosure(any(), any(), any(), any(), any(), any());
        verify(cases, never()).save(any());
        assertThat(order.lines().get(1).cancelledQuantity()).isEqualTo(5);
    }

    @Test
    @DisplayName("BE-16: an order from before RTM-RETURNED that still owes the units gets an OPEN case; nothing is "
            + "closed or settled for Sales")
    void legacyOwedUnitsOpenTheCase() {
        Order order = partlyReturned(DeliveryFailureReason.REFUSED);
        // Before RTM-RETURNED the units of a returned shipment were owed again: the backfill marks them off the
        // shipment (units_closed_at) while the line still owes them.
        order.restoreShipments(order.shipments().stream().map(s -> s.id().equals(S2)
                ? copy(s).restoreUnitsClosed(day(2)) : s).toList());
        assertThat(order.owesUnitsOf(S2)).isTrue();

        service.goodsReceived(receipt(order, UUID.randomUUID(),
                new ReturnedGoodsReceived.Carton("LPN-1", "LID-90", "L1", 5, null)));

        verify(orderService, never()).settleShipmentClosure(any(), any(), any(), any(), any(), any());
        ArgumentCaptor<DeliveryFailureCase> saved = ArgumentCaptor.forClass(DeliveryFailureCase.class);
        verify(cases).save(saved.capture());
        assertThat(saved.getValue().status()).isEqualTo(DeliveryFailureCase.Status.OPEN);
        assertThat(order.lines().get(1).cancelledQuantity()).isZero();
    }

    @Test
    @DisplayName("#377 rows: units closed when the shipment was reported - the receipt closes nothing again")
    void unitsClosedAtTheReportCloseNothingAgain() {
        Order order = partlyReturned();
        order.closeReturnedShipment(S2, day(2), day(2), STAFF);
        order.pullDomainEvents();

        service.goodsReceived(receipt(order, UUID.randomUUID(),
                new ReturnedGoodsReceived.Carton("LPN-1", "LID-90", "L1", 5, null)));

        verify(orderService, never()).settleShipmentClosure(any(), any(), any(), any(), any(), any());
        assertThat(order.lines().get(1).cancelledQuantity()).isEqualTo(5);
    }

    /** Cups on S1 (6 of 10, batch 1), the rest of the line still to ship; S1 failed as LOST. */
    private Order firstBatchLost() {
        Order order = OrderFixtures.released();
        order.decidePartialShipment(true);
        order.startPicking(STAFF, NOW);
        order.recordHandover(new ShipmentHandover(S1, List.of(new ShipmentHandover.Line(order.lines().get(0).id(), 6)),
                NOW, STAFF));
        order.recordShipmentDeliveryFailed(S1, DeliveryFailureReason.LOST, null, day(1), STAFF);
        when(orders.findByIdForUpdate(order.id())).thenReturn(Optional.of(order));
        when(orders.findById(order.id())).thenReturn(Optional.of(order));
        return order;
    }

    @Test
    @DisplayName("audit r2 lifecycle M-3: closed as lost, then found and brought back while 4 cups of the same line are "
            + "still to ship - not taken for a legacy row: the receipt closes and settles nothing again, its case is "
            + "a record closed at once, and no OPEN case keeps the order from settling")
    void aLostShipmentFoundLaterIsARecord() {
        Order order = firstBatchLost();
        order.closeLostShipment(S1, "Hãng xác nhận thất lạc", day(2), STAFF);
        order.recordShipmentReturned(S1, day(9), STAFF);
        order.pullDomainEvents();
        assertThat(order.unshippedUnits(order.lines().get(0).id())).as("batch 2 of the same line").isEqualTo(4);

        service.goodsReceived(new ReturnedGoodsReceived(UUID.randomUUID(), "RR-9", UUID.randomUUID(),
                order.id().value(), order.orderNumber().value(), order.customerId(), S1, null, "Q-01",
                List.of(new ReturnedGoodsReceived.Carton("LPN-1", "CUP-12OZ", "L1", 6, null)), STAFF, day(10),
                List.of(), List.of()));

        verify(orderService, never()).settleShipmentClosure(any(), any(), any(), any(), any(), any());
        ArgumentCaptor<DeliveryFailureCase> saved = ArgumentCaptor.forClass(DeliveryFailureCase.class);
        verify(cases, org.mockito.Mockito.times(2)).save(saved.capture());
        assertThat(saved.getAllValues().getLast().status()).as("not an OPEN decision")
                .isEqualTo(DeliveryFailureCase.Status.CANCELLED);
    }

    @Test
    @DisplayName("audit r2 lifecycle M-3, the exit: an OPEN case left by the old check, its shipment owed to nobody - "
            + "Sales cancelling it close the case alone (not batch 2), and it never keeps the order from settling")
    void aStrayOpenCaseHasAnExit() {
        Order order = firstBatchLost();
        order.closeLostShipment(S1, "Hãng xác nhận thất lạc", day(2), STAFF);
        order.recordShipmentReturned(S1, day(9), STAFF);
        DeliveryFailureCase stray = DeliveryFailureCase.open(UUID.randomUUID(), order.id().value(), S1, null,
                UUID.randomUUID(), "RR-9", UUID.randomUUID(), DeliveryFailureReason.LOST, null, Map.of(
                        order.lines().get(0).id(), 6), List.of(), day(10));
        when(cases.find(stray.id())).thenReturn(Optional.of(stray));
        when(cases.ofOrder(order.id().value())).thenReturn(List.of(stray));
        int cancelledBefore = order.lines().get(0).cancelledQuantity();

        service.cancelUndelivered(order.id().value(), stray.id(), new DeliveryFailureService.Cancel(
                "Hàng thất lạc đã được hãng tìm thấy, không còn nợ khách", null, DeliveryFailureReason.LOST,
                DeliveryFailureCase.TerminationBasis.AGREED), STAFF);

        assertThat(stray.status()).isEqualTo(DeliveryFailureCase.Status.CANCELLED);
        assertThat(order.lines().get(0).cancelledQuantity()).as("batch 2 is not closed with it")
                .isEqualTo(cancelledBefore);
        verify(orderService, never()).closeRemainder(any(), any(), any(), any(), any());
        verify(orderService, never()).closeUndelivered(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("audit r3 LM-1, the receipt's own transaction: held while S1 stood delivered, S2's refund settled "
            + "earlier, S1 corrected to a failure and brought back - its receipt closes and settles S1 and the order, "
            + "RETURNED, waits for the release instead of moving (the hold trigger rolled the receipt back)")
    void aHeldOrderIsNotMovedByTheReceipt() {
        SettlementCandidates held = mock(SettlementCandidates.class);
        DeliveryFailureService guarded = new DeliveryFailureService(orders, cases, orderService,
                mock(ShippingWarehouseService.class), payments, mock(OrderEventPublisher.class),
                mock(org.springframework.context.ApplicationEventPublisher.class), held,
                new FailedDeliveryReplyDays(mock(com.stockflow.order.internal.domain.SalesContractRepository.class), new ContractProperties(2, 5, 6, 8)),
                mock(DeliveryBatchService.class), mock(com.stockflow.order.internal.domain.TaxRates.class),
                Clock.fixed(CLOCK, ZoneOffset.UTC));
        Order order = partlyReturned();
        order.closeReturnedShipment(S2, day(3), day(3), STAFF);
        order.correctShipmentToFailed(S1, DeliveryFailureReason.DAMAGED, null, day(3), STAFF);
        order.recordShipmentReturned(S1, day(4), STAFF);
        order.pullDomainEvents();
        order.pullTransitions();
        UUID id = order.id().value();
        when(held.completionHeld(id)).thenReturn(true);
        when(cases.ofOrder(id)).thenReturn(List.of());
        // What S2's closure made refundable was refunded before; S1's settlement makes nothing new refundable.
        when(payments.refundProgress(id)).thenReturn(new com.stockflow.payment.api.RefundProgress(
                new java.math.BigDecimal("200000"), new java.math.BigDecimal("200000")));
        when(payments.installmentStanding(id)).thenReturn(new com.stockflow.payment.api.InstallmentStanding(id, true,
                true, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, new java.math.BigDecimal("300000"),
                new java.math.BigDecimal("300000"), null));

        guarded.goodsReceived(new ReturnedGoodsReceived(UUID.randomUUID(), "RR-S1", UUID.randomUUID(), id,
                order.orderNumber().value(), order.customerId(), S1, null, "Q-01",
                List.of(new ReturnedGoodsReceived.Carton("LPN-9", "CUP-12OZ", "L1", 10, null)), STAFF, day(5),
                List.of(), List.of()));

        verify(orderService).settleShipmentClosure(eq(order), any(), eq(SettleShipmentReturnCommand.Cause.CARRIER_RETURN),
                any(), eq(STAFF), eq(CLOCK));
        assertThat(order.status()).isEqualTo(com.stockflow.order.api.OrderStatus.RETURNED);
        assertThat(order.pullTransitions()).isEmpty();
        verify(orders, never()).save(any());
    }

    // ------------------------------------------------------------------ redelivery spec R1: waiting for Sales

    private DeliveryFailureCase receivedWhileWaiting(Order order) {
        service.goodsReceived(receipt(order, UUID.randomUUID(),
                new ReturnedGoodsReceived.Carton("LPN-1", "LID-90", "L1", 5, null)));
        ArgumentCaptor<DeliveryFailureCase> saved = ArgumentCaptor.forClass(DeliveryFailureCase.class);
        verify(cases).save(saved.capture());
        DeliveryFailureCase failure = saved.getValue();
        when(cases.find(failure.id())).thenReturn(Optional.of(failure));
        when(cases.ofOrder(order.id().value())).thenReturn(List.of(failure));
        return failure;
    }

    @Test
    @DisplayName("R1: a customer-caused return waits for Sales - no settlement, units owed again, the case OPEN; P7c: "
            + "the order is not held, it follows its shipments to PARTIALLY_FULFILLED")
    void customerCausedReturnWaitsForSales() {
        Order order = partlyReturned(DeliveryFailureReason.CUSTOMER_ABSENT);

        DeliveryFailureCase failure = receivedWhileWaiting(order);

        verify(orderService, never()).settleShipmentClosure(any(), any(), any(), any(), any(), any());
        verify(orderService, never()).saveClosed(any());
        verify(orderService).recordDeliveryFailureHold(order, Order.HoldForDecision.NONE, STAFF, day(4));
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.OPEN);
        assertThat(order.heldForDeliveryFailure()).isFalse();
        assertThat(order.status()).isEqualTo(com.stockflow.order.api.OrderStatus.PARTIALLY_FULFILLED);
        assertThat(order.owesUnitsOf(S2)).isTrue();
        assertThat(order.lines().get(1).cancelledQuantity()).isZero();
        // CHAT-HOP-DONG D11.3 (F14): the case opened is said, for the chat's card - ids and the status only.
        org.mockito.ArgumentCaptor<Object> said = org.mockito.ArgumentCaptor.forClass(Object.class);
        verify(publisher, org.mockito.Mockito.atLeastOnce()).publishEvent(said.capture());
        assertThat(said.getAllValues()).filteredOn(com.stockflow.contracts.DeliveryFailureCaseChanged.class::isInstance)
                .singleElement().satisfies(event -> {
                    var changed = (com.stockflow.contracts.DeliveryFailureCaseChanged) event;
                    assertThat(changed.caseId()).isEqualTo(failure.id());
                    assertThat(changed.status()).isEqualTo("OPEN");
                    assertThat(changed.customerId()).isEqualTo(order.customerId());
                });
    }

    @Test
    @DisplayName("r2: a load-level OTHER waits for Sales too")
    void anOtherReasonWaitsForSales() {
        Order order = partlyReturned(DeliveryFailureReason.OTHER);

        DeliveryFailureCase failure = receivedWhileWaiting(order);

        verify(orderService, never()).settleShipmentClosure(any(), any(), any(), any(), any(), any());
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.OPEN);
        assertThat(failure.failureReason()).isEqualTo(DeliveryFailureReason.OTHER);
    }

    @Test
    @DisplayName("r2: a shipment reported back with no reason waits too; its case says OTHER")
    void aShipmentWithoutReasonWaitsForSales() {
        Order order = partlyReturned(null);

        DeliveryFailureCase failure = receivedWhileWaiting(order);

        verify(orderService, never()).settleShipmentClosure(any(), any(), any(), any(), any(), any());
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.OPEN);
        assertThat(order.owesUnitsOf(S2)).isTrue();
        assertThat(order.heldForDeliveryFailure()).as("P7c: no hold, the case waits").isFalse();
    }

    @Test
    @DisplayName("A2: a customer-caused return on an order a customer's claim holds settles at the receipt, as today")
    void customerCausedReturnOnARmaOrderSettlesAsToday() {
        Order order = OrderFixtures.released();
        order.startPicking(STAFF, NOW);
        order.markPacked(NOW, STAFF);
        order.recordHandover(new ShipmentHandover(S2, List.of(
                new ShipmentHandover.Line(order.lines().get(0).id(), 10),
                new ShipmentHandover.Line(order.lines().get(1).id(), 5)), NOW, STAFF));
        order.recordShipmentDelivered(S2, day(1), STAFF);
        order.requestReturn(STAFF, day(2), "khách khiếu nại");
        order.correctShipmentToFailed(S2, DeliveryFailureReason.CUSTOMER_ABSENT, null, day(2), STAFF);
        order.recordShipmentReturned(S2, day(3), STAFF);
        order.pullDomainEvents();
        when(orders.findByIdForUpdate(order.id())).thenReturn(Optional.of(order));

        service.goodsReceived(receipt(order, UUID.randomUUID(),
                new ReturnedGoodsReceived.Carton("LPN-1", "CUP-12OZ", "L1", 10, null)));

        verify(orderService).settleShipmentClosure(eq(order), any(),
                eq(SettleShipmentReturnCommand.Cause.CARRIER_RETURN), any(), eq(STAFF), eq(CLOCK));
        verify(orderService, never()).recordDeliveryFailureHold(any(), any(), any(), any());
        assertThat(order.status()).isEqualTo(com.stockflow.order.api.OrderStatus.RETURN_REQUESTED);
    }

    @Test
    @DisplayName("BE-13 on the new path: a second receipt of a waiting shipment only adds its cartons")
    void aSecondReceiptOfAWaitingShipmentOnlyAddsCartons() {
        Order order = partlyReturned(DeliveryFailureReason.REFUSED);
        DeliveryFailureCase failure = receivedWhileWaiting(order);
        when(cases.findByShipment(S2)).thenReturn(Optional.of(failure));
        when(cases.appendCartons(eq(failure.id()), anyList())).thenReturn(1);

        service.goodsReceived(receipt(order, UUID.randomUUID(),
                new ReturnedGoodsReceived.Carton("LPN-2", "LID-90", "L1", 5, null)));

        verify(cases).appendCartons(eq(failure.id()), anyList());
        verify(orderService, org.mockito.Mockito.times(1)).recordDeliveryFailureHold(any(), any(), any(), any());
        verify(orderService, never()).settleShipmentClosure(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("r2: terminating an OPEN case without the cause Sales found is refused, field cause")
    void aCancellationWithoutCauseIsRefused() {
        Order order = partlyReturned(DeliveryFailureReason.REFUSED);
        DeliveryFailureCase failure = receivedWhileWaiting(order);

        assertThatThrownBy(() -> service.cancelUndelivered(order.id().value(), failure.id(),
                new DeliveryFailureService.Cancel("Khách huỷ", null), STAFF))
                .isInstanceOfSatisfying(com.stockflow.common.error.BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(com.stockflow.common.error.ErrorCode.VALIDATION_FAILED);
                    assertThat(e.fieldErrors()).extracting(com.stockflow.common.api.FieldError::field)
                            .containsExactly("cause");
                });
        verify(orderService, never()).closeUndelivered(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("A1 default: a customer's cause keeps the shipping fee owed - nothing waived; the cause is recorded, "
            + "the carrier's reason untouched")
    void aCustomerCauseWaivesNothing() {
        Order order = partlyReturned(DeliveryFailureReason.OTHER);
        DeliveryFailureCase failure = receivedWhileWaiting(order);

        service.cancelUndelivered(order.id().value(), failure.id(), new DeliveryFailureService.Cancel(
                "Khách từ chối, huỷ phần chưa giao", null, DeliveryFailureReason.REFUSED,
                DeliveryFailureCase.TerminationBasis.AGREED), STAFF);

        // P7c: the order is not held - PARTIALLY_FULFILLED with the units owed again - so its rest closes as not held.
        verify(orderService).closeRemainderOfReturn(eq(order.id().value()), any(), any(),
                eq(new OrderServiceImpl.ReturnsClosed(java.util.Set.of(), java.util.Set.of(S2))),
                eq(STAFF), any());
        verify(orderService, never()).closeUndelivered(any(), any(), any(), any(), any(), any());
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.CANCELLED);
        assertThat(failure.decidedCause()).isEqualTo(DeliveryFailureReason.REFUSED);
        assertThat(failure.failureReason()).isEqualTo(DeliveryFailureReason.OTHER);
    }

    @Test
    @DisplayName("A1: a cause Sales found not to be the customer's keeps today's Q-19 waiver for the returned shipment")
    void aNonCustomerCauseKeepsTheQ19Waiver() {
        Order order = partlyReturned(DeliveryFailureReason.CUSTOMER_ABSENT);
        DeliveryFailureCase failure = receivedWhileWaiting(order);

        service.cancelUndelivered(order.id().value(), failure.id(), new DeliveryFailureService.Cancel(
                "Hãng giao sai giờ hẹn, không do khách", null, DeliveryFailureReason.OTHER,
                DeliveryFailureCase.TerminationBasis.AGREED), STAFF);

        verify(orderService).closeRemainderOfReturn(eq(order.id().value()), any(), any(),
                eq(new OrderServiceImpl.ReturnsClosed(java.util.Set.of(S2), java.util.Set.of())),
                eq(STAFF), any());
        verify(orderService, never()).closeUndelivered(any(), any(), any(), any(), any(), any());
        assertThat(failure.decidedCause()).isEqualTo(DeliveryFailureReason.OTHER);
    }

    @Test
    @DisplayName("D58: a case of a row backfilled before RTM-RETURNED, decided now for a cause not the customer's, "
            + "waives nothing - its termination keeps the money rules it had")
    void aLegacyOwedCaseKeepsItsOldMoney() {
        // Before RTM-RETURNED: reported back, the order went PARTIALLY_FULFILLED and was held for the failed delivery;
        // the backfill marked the shipment's units off it, owed again, with no path_fixed_at.
        Order order = partlyReturned(DeliveryFailureReason.LOST);
        order.restoreShipments(order.shipments().stream().map(s -> !s.id().equals(S2) ? s
                : new OrderShipment(s.id(), s.quantities(), s.amount(), s.handedOverAt(), s.handedOverBy(), s.status(),
                        s.outcomeAt(), s.outcomeBy(), DeliveryFailureReason.REFUSED, null, s.carriage())
                        .restoreDeliveryBatch(s.deliveryBatchId()).restoreUnitsClosed(day(2))).toList());
        order.putOnHold(com.stockflow.order.api.HoldReason.CUSTOMER, "chờ quyết định", STAFF, day(2));
        order.restoreLifecycle(com.stockflow.order.api.HoldReason.DELIVERY_FAILED,
                com.stockflow.order.api.OrderStatus.PARTIALLY_FULFILLED, "REFUSED", order.shippedAt(),
                order.deliveredAt(), order.deliveryFailureReason(), null, null, null);
        DeliveryFailureCase failure = receivedWhileWaiting(order);
        assertThat(failure.openedAt()).as("its own receipt, after the backfill's date").isEqualTo(day(4));
        assertThat(DeliveryFailureService.owedAgainAtItsReceipt(order, failure)).isFalse();

        service.cancelUndelivered(order.id().value(), failure.id(), new DeliveryFailureService.Cancel(
                "Hãng giao sai, không do khách", null, DeliveryFailureReason.OTHER,
                DeliveryFailureCase.TerminationBasis.AGREED), STAFF);

        verify(orderService).closeUndelivered(eq(order.id().value()), any(), any(),
                org.mockito.ArgumentMatchers.isNull(), eq(STAFF), any());
        verify(orderService, never()).closeRemainderOfReturn(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("the A1 switch: the customer's three waive nothing, every other cause waives, no cause waives nothing")
    void theA1Switch() {
        for (DeliveryFailureReason cause : DeliveryFailureReason.values()) {
            assertThat(DeliveryFailureService.waivesShippingFeeOnTermination(cause)).as(cause.name())
                    .isEqualTo(!cause.customerAttributable());
        }
        assertThat(DeliveryFailureService.waivesShippingFeeOnTermination(null)).isFalse();
    }

    @Test
    @DisplayName("R3: a waiting case reads its answer period - the configured default for a contract without the clause "
            + "- and is overdue once it ends")
    void aWaitingCaseHasItsDueDay() {
        Order order = partlyReturned(DeliveryFailureReason.REFUSED);
        DeliveryFailureCase failure = receivedWhileWaiting(order);

        DeliveryFailureService.CaseView view = service.ofOrder(order.id().value()).getFirst();

        assertThat(view.awaitingDecision()).isTrue();
        assertThat(view.replyDays()).isEqualTo(7);
        assertThat(view.contractHasFailedDeliveryClause()).isFalse();
        // Opened day(4) = 2026-10-31 (VN); seven days answer through 07/11, so it ends at the start of 08/11.
        assertThat(view.decisionDueAt()).isEqualTo(Instant.parse("2026-11-07T17:00:00Z"));
        assertThat(view.overdue()).as("CLOCK is day 5").isFalse();
        assertThat(failure.openedAt()).isEqualTo(day(4));
    }

    // ------------------------------------------------------------------ 17 §4.15 step 62: a case from the report on

    /** The case {@code OrderServiceImpl.recordShipmentReturned} opens when the carrier reports S2 back. */
    private DeliveryFailureCase openedAtReport(Order order) {
        OrderShipment s2 = order.shipments().stream().filter(s -> s.id().equals(S2)).findFirst().orElseThrow();
        DeliveryFailureCase failure = DeliveryFailureCase.openAtReport(UUID.randomUUID(), order.id().value(), S2,
                s2.deliveryBatchId(), UUID.randomUUID(), s2.failureReason(), s2.failureNote(), s2.quantities(), day(2));
        when(cases.findByShipment(S2)).thenReturn(Optional.of(failure));
        when(cases.find(failure.id())).thenReturn(Optional.of(failure));
        when(cases.ofOrder(order.id().value())).thenReturn(List.of(failure));
        return failure;
    }

    @Test
    @DisplayName("17 §4.15 step 62/66: the case opened at the report takes the receipt - its answer period starts there "
            + "- and the order is not held for it (P7c): it follows its shipments; no second case")
    void theReportsCaseTakesTheReceipt() {
        Order order = partlyReturned(DeliveryFailureReason.REFUSED);
        DeliveryFailureCase failure = openedAtReport(order);
        assertThat(failure.awaitingReceipt()).isTrue();

        service.goodsReceived(receipt(order, UUID.randomUUID(),
                new ReturnedGoodsReceived.Carton("LPN-1", "LID-90", "L1", 5, null)));

        assertThat(failure.awaitingReceipt()).isFalse();
        assertThat(failure.goodsBackAt()).isEqualTo(day(4));
        assertThat(failure.openedAt()).as("still the report's").isEqualTo(day(2));
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.OPEN);
        verify(cases).appendCartons(eq(failure.id()), anyList());
        verify(cases, org.mockito.Mockito.times(1)).save(any());
        verify(orderService).recordDeliveryFailureHold(order, Order.HoldForDecision.NONE, STAFF, day(4));
        assertThat(order.heldForDeliveryFailure()).isFalse();
        assertThat(order.status()).isEqualTo(com.stockflow.order.api.OrderStatus.PARTIALLY_FULFILLED);
        assertThat(order.owesUnitsOf(S2)).isTrue();
    }

    @Test
    @DisplayName("review C1 / item 9: Sales terminate before the goods are back, as agreed - the return on its way is "
            + "closed with the rest (A1 by the cause: the customer's keeps the fee), the basis recorded; the late "
            + "receipt only books the goods in: no hold, no settlement, no second case or fee")
    void terminatedBeforeTheReceiptThenReceived() {
        Order order = partlyReturned(DeliveryFailureReason.REFUSED);
        DeliveryFailureCase failure = openedAtReport(order);

        service.cancelUndelivered(order.id().value(), failure.id(), new DeliveryFailureService.Cancel(
                "Khách đồng ý huỷ phần chưa giao", null, DeliveryFailureReason.REFUSED,
                DeliveryFailureCase.TerminationBasis.AGREED), STAFF);

        verify(orders).save(order);
        verify(orderService).closeRemainderOfReturn(eq(order.id().value()), any(), any(),
                eq(new OrderServiceImpl.ReturnsClosed(java.util.Set.of(), java.util.Set.of(S2))), eq(STAFF), any());
        assertThat(order.status()).isEqualTo(com.stockflow.order.api.OrderStatus.PARTIALLY_FULFILLED);
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.CANCELLED);
        assertThat(failure.terminationBasis()).isEqualTo(DeliveryFailureCase.TerminationBasis.AGREED);
        assertThat(failure.awaitingReceipt()).isTrue();
        // What OrderServiceImpl.closeRemainderOfReturn does to the order (a mock here).
        order.closeRemainder(com.stockflow.order.api.CancellationReasonCode.DELIVERY_FAILED, "Khách im lặng quá hạn",
                null, STAFF, CLOCK);

        service.goodsReceived(receipt(order, UUID.randomUUID(),
                new ReturnedGoodsReceived.Carton("LPN-1", "LID-90", "L1", 5, null)));

        assertThat(failure.awaitingReceipt()).as("the receipt is recorded on the terminated case").isFalse();
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.CANCELLED);
        verify(orderService, never()).recordDeliveryFailureHold(any(), any(), any(), any());
        verify(orderService, never()).settleShipmentClosure(any(), any(), any(), any(), any(), any());
        assertThat(order.heldForDeliveryFailure()).isFalse();
    }

    @Test
    @DisplayName("review A1 (owner decision 8): a termination by notice before the goods are back is refused, field "
            + "basis, before anything changes - the answer period has not even started")
    void aNoticeBeforeTheGoodsAreBackIsRefused() {
        Order order = partlyReturned(DeliveryFailureReason.REFUSED);
        DeliveryFailureCase failure = openedAtReport(order);

        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(() -> service.cancelUndelivered(
                order.id().value(), failure.id(), new DeliveryFailureService.Cancel("Khách im lặng", null,
                        DeliveryFailureReason.REFUSED, DeliveryFailureCase.TerminationBasis.NOTICE), STAFF));

        assertThat(thrown).isInstanceOf(com.stockflow.common.error.BusinessException.class);
        assertThat(((com.stockflow.common.error.BusinessException) thrown).fieldErrors())
                .anySatisfy(field -> assertThat(field.field()).isEqualTo("basis"));
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.OPEN);
        verify(orderService, never()).closeRemainderOfReturn(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("item 9: a termination says on what footing - without its basis it is refused, field basis, before "
            + "anything changes")
    void aTerminationWithoutBasisIsRefused() {
        Order order = partlyReturned(DeliveryFailureReason.REFUSED);
        DeliveryFailureCase failure = openedAtReport(order);

        assertThatThrownBy(() -> service.cancelUndelivered(order.id().value(), failure.id(),
                new DeliveryFailureService.Cancel("Khách huỷ", null, DeliveryFailureReason.REFUSED, null), STAFF))
                .isInstanceOfSatisfying(com.stockflow.common.error.BusinessException.class, e ->
                        assertThat(e.fieldErrors()).extracting(com.stockflow.common.api.FieldError::field)
                                .containsExactly("basis"));
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.OPEN);
        assertThat(order.status()).as("P9 (GT-34): a failure leaves the order SHIPPED")
                .isEqualTo(com.stockflow.order.api.OrderStatus.SHIPPED);
    }

    @Test
    @DisplayName("review lifecycle m1 / money m3: another OPEN case of the order needs its own cause (otherCauses); "
            + "one cause is never copied onto every case")
    void everyOpenCaseNeedsItsOwnCause() {
        Order order = partlyReturned(DeliveryFailureReason.REFUSED);
        DeliveryFailureCase failure = openedAtReport(order);
        DeliveryFailureCase other = DeliveryFailureCase.openAtReport(UUID.randomUUID(), order.id().value(),
                UUID.randomUUID(), null, UUID.randomUUID(), DeliveryFailureReason.CUSTOMER_ABSENT, null,
                Map.of(order.lines().get(0).id(), 2), day(2));
        when(cases.ofOrder(order.id().value())).thenReturn(List.of(failure, other));

        assertThatThrownBy(() -> service.cancelUndelivered(order.id().value(), failure.id(),
                new DeliveryFailureService.Cancel("Khách huỷ", null, DeliveryFailureReason.REFUSED,
                        DeliveryFailureCase.TerminationBasis.AGREED), STAFF))
                .isInstanceOfSatisfying(com.stockflow.common.error.BusinessException.class, e ->
                        assertThat(e.fieldErrors()).extracting(com.stockflow.common.api.FieldError::field)
                                .containsExactly("otherCauses"));

        service.cancelUndelivered(order.id().value(), failure.id(), new DeliveryFailureService.Cancel("Khách huỷ",
                null, DeliveryFailureReason.REFUSED, DeliveryFailureCase.TerminationBasis.AGREED,
                Map.of(other.id(), DeliveryFailureReason.OTHER)), STAFF);

        assertThat(failure.decidedCause()).isEqualTo(DeliveryFailureReason.REFUSED);
        assertThat(other.decidedCause()).isEqualTo(DeliveryFailureReason.OTHER);
    }

    @Test
    @DisplayName("review money M1 (owner decision 7): a case decided to deliver again for a cause not the customer's "
            + "and terminated before its handover keeps the Q-19 waiver, per case, by the cause recorded at the decision")
    void aRedeliveryTerminatedBeforeItsHandoverIsWeighedByItsCause() {
        Order order = partlyReturned(DeliveryFailureReason.REFUSED);
        DeliveryFailureCase failure = receivedWhileWaiting(order);
        failure.redeliver(new DeliveryFailureCase.Redelivery(com.stockflow.order.internal.domain.RedeliveryMode.OWN_TRIP,
                null, java.math.BigDecimal.ZERO, java.math.BigDecimal.TEN, java.math.BigDecimal.ZERO),
                DeliveryFailureReason.OTHER, "Kho giao nhầm địa chỉ", STAFF, day(5));

        service.cancelUndelivered(order.id().value(), failure.id(), new DeliveryFailureService.Cancel("Khách huỷ",
                null, null, DeliveryFailureCase.TerminationBasis.AGREED), STAFF);

        verify(orderService).closeRemainderOfReturn(eq(order.id().value()), any(), any(),
                eq(new OrderServiceImpl.ReturnsClosed(java.util.Set.of(S2), java.util.Set.of())), eq(STAFF), any());
        verify(orderService, never()).closeUndelivered(any(), any(), any(), any(), any(), any());
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.CANCELLED);
        assertThat(failure.decidedCause()).as("the decision's cause stays").isEqualTo(DeliveryFailureReason.OTHER);
    }

    private static OrderShipment copy(OrderShipment s) {
        return new OrderShipment(s.id(), s.quantities(), s.amount(), s.handedOverAt(), s.handedOverBy(), s.status(),
                s.outcomeAt(), s.outcomeBy(), s.failureReason(), s.failureNote(), s.carriage())
                .restoreDeliveryBatch(s.deliveryBatchId());
    }
}
