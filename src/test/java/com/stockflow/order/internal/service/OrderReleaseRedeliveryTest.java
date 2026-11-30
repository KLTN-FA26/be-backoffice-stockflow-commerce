package com.stockflow.order.internal.service;

import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.internal.domain.DeliveryBatchRecords;
import com.stockflow.order.internal.domain.DeliveryFailureCase;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.RedeliveryMode;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.payment.api.PaymentService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.stockflow.order.internal.service.OrderFixtures.NOW;
import static com.stockflow.order.internal.service.OrderFixtures.STAFF;
import static com.stockflow.order.internal.service.OrderFixtures.WAREHOUSE;
import static com.stockflow.order.internal.service.OrderFixtures.codeOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WF-05 redelivery spec A9 (D58 (3)(a)) and review round of PR #540 + #541 (owner decisions 2-3): while goods delivered
 * again are released and not handed over - on a trip of their own or with the next batch - nothing more of the order is
 * released ({@code DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT}); a trip of its own waits for the batch on its way out.
 */
class OrderReleaseRedeliveryTest {

    private final OrderRepository repository = mock(OrderRepository.class);
    private final WarehouseDirectory warehouses = mock(WarehouseDirectory.class);
    private final OrderStockAllocation allocation = mock(OrderStockAllocation.class);
    private final DeliveryFailureCases cases = mock(DeliveryFailureCases.class);
    private final DeliveryBatchService batches = mock(DeliveryBatchService.class);
    private final OrderService orderService = mock(OrderService.class);
    private final DeliveryBatchRecords records = mock(DeliveryBatchRecords.class);
    private final OrderReleaseService service = new OrderReleaseService(repository, warehouses,
            mock(OrderEventPublisher.class), orderService, Clock.fixed(NOW, ZoneOffset.UTC),
            mock(PaymentService.class), allocation, mock(ShippingWarehouseService.class), batches, records, cases);

    private DeliveryFailureCase released(Order order, RedeliveryMode mode) {
        UUID batch = UUID.randomUUID();
        var failure = DeliveryFailureCase.open(UUID.randomUUID(), order.id().value(), UUID.randomUUID(), batch,
                UUID.randomUUID(), "RR-7", WAREHOUSE, DeliveryFailureReason.CUSTOMER_ABSENT, null,
                Map.of(UUID.randomUUID(), 4), List.of(), Instant.parse("2026-12-01T03:00:00Z"));
        failure.redeliver(new DeliveryFailureCase.Redelivery(mode,
                mode == RedeliveryMode.WITH_NEXT_BATCH ? UUID.randomUUID() : null, BigDecimal.ZERO, BigDecimal.TEN,
                BigDecimal.ZERO, null, null), DeliveryFailureReason.CUSTOMER_ABSENT, "deliver", STAFF, NOW);
        failure.release(STAFF, NOW);
        return failure;
    }

    @Test
    @DisplayName("A9: an own-trip redelivery released and not handed over refuses the next release")
    void anOwnTripInFlightHoldsTheNextBatch() {
        Order order = OrderFixtures.confirmed();
        when(repository.findByIdForUpdate(order.id())).thenReturn(Optional.of(order));
        when(warehouses.codeOf(WAREHOUSE)).thenReturn(Optional.of("HCM"));
        when(cases.ofOrder(order.id().value())).thenReturn(List.of(released(order, RedeliveryMode.OWN_TRIP)));

        assertThat(codeOf(() -> service.release(order.id().value(), WAREHOUSE, STAFF)))
                .isEqualTo(ErrorCode.DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT);
        verify(allocation, never()).allocate(any(), anyString());
        verify(allocation, never()).allocate(any(), anyString(), any());
    }

    @Test
    @DisplayName("Review M2 / S6 (owner decision 3): goods riding with the next batch, released and not handed over, "
            + "hold the next release too")
    void aRideWithTheNextBatchInFlightHoldsTheNextRelease() {
        Order order = OrderFixtures.confirmed();
        when(repository.findByIdForUpdate(order.id())).thenReturn(Optional.of(order));
        when(warehouses.codeOf(WAREHOUSE)).thenReturn(Optional.of("HCM"));
        when(cases.ofOrder(order.id().value())).thenReturn(List.of(released(order, RedeliveryMode.WITH_NEXT_BATCH)));

        assertThat(codeOf(() -> service.release(order.id().value(), WAREHOUSE, STAFF)))
                .isEqualTo(ErrorCode.DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT);
    }

    @Test
    @DisplayName("Review m1: a redelivery decided before PR 2 (no mode), released, keeps the rule it had - not in flight")
    void aLegacyReleasedRedeliveryIsNotInFlight() {
        Order order = OrderFixtures.confirmed();
        when(repository.findByIdForUpdate(order.id())).thenReturn(Optional.of(order));
        when(warehouses.codeOf(WAREHOUSE)).thenReturn(Optional.of("HCM"));
        var legacy = new DeliveryFailureCase(UUID.randomUUID(), order.id().value(), UUID.randomUUID(), null,
                UUID.randomUUID(), "RR-1", WAREHOUSE, DeliveryFailureReason.CUSTOMER_ABSENT, null,
                Map.of(UUID.randomUUID(), 4), List.of(), NOW, DeliveryFailureCase.Status.REDELIVERY, STAFF, NOW, "old",
                null, null, true, NOW, STAFF, null, null, null, null, 1L);
        when(cases.ofOrder(order.id().value())).thenReturn(List.of(legacy));

        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(
                () -> service.release(order.id().value(), WAREHOUSE, STAFF));
        assertThat(thrown instanceof com.stockflow.common.error.BusinessException e
                && e.errorCode() == ErrorCode.DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT).isFalse();
    }

    @Test
    @DisplayName("Review M1 / m3 (owner decision 2): a trip of its own waits for the batch on its way out - never "
            + "loaded with it")
    void anOwnTripWaitsForTheBatchOnItsWayOut() {
        Order order = OrderFixtures.confirmed();
        when(repository.findByIdForUpdate(order.id())).thenReturn(Optional.of(order));
        when(warehouses.codeOf(WAREHOUSE)).thenReturn(Optional.of("HCM"));
        UUID batch = UUID.randomUUID();
        var failure = DeliveryFailureCase.open(UUID.randomUUID(), order.id().value(), UUID.randomUUID(), batch,
                UUID.randomUUID(), "RR-8", WAREHOUSE, DeliveryFailureReason.CUSTOMER_ABSENT, null,
                Map.of(UUID.randomUUID(), 4), List.of(), Instant.parse("2026-12-01T03:00:00Z"));
        failure.redeliver(new DeliveryFailureCase.Redelivery(RedeliveryMode.OWN_TRIP, null, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.ZERO, null, null), DeliveryFailureReason.CUSTOMER_ABSENT, "deliver", STAFF,
                NOW);
        when(cases.ofOrder(order.id().value())).thenReturn(List.of(failure));
        when(batches.onItsWayOut(order)).thenReturn(Optional.of(new com.stockflow.order.internal.domain.DeliveryBatch(
                UUID.randomUUID(), 2, null, null, List.of())));

        assertThat(codeOf(() -> service.release(order.id().value(), WAREHOUSE, STAFF)))
                .isEqualTo(ErrorCode.DELIVERY_FAILURE_BATCH_IN_FLIGHT);
        verify(allocation, never()).allocate(any(), anyString(), any());
    }

    @Test
    @DisplayName("Review C1 (owner decision 1): two returns riding with the same next batch are released with it in "
            + "one step - the batch recorded first, both cases at that same moment; nothing is stranded")
    void everyCaseRidingWithTheBatchIsReleasedWithIt() {
        UUID partner = UUID.randomUUID();
        Order order = mock(Order.class);
        when(order.id()).thenReturn(new com.stockflow.order.internal.domain.OrderId(UUID.randomUUID()));
        when(order.status()).thenReturn(com.stockflow.order.api.OrderStatus.PARTIALLY_FULFILLED);
        when(order.releasedAt()).thenReturn(NOW.minusSeconds(3600));
        UUID orderId = order.id().value();
        when(repository.findByIdForUpdate(any())).thenReturn(Optional.of(order));
        when(warehouses.codeOf(WAREHOUSE)).thenReturn(Optional.of("HCM"));
        when(orderService.findById(orderId)).thenReturn(Optional.of(mock(com.stockflow.order.api.OrderSummary.class)));
        DeliveryFailureCase first = riding(orderId, partner, "RR-1", NOW.minusSeconds(120));
        DeliveryFailureCase second = riding(orderId, partner, "RR-2", NOW.minusSeconds(60));
        when(cases.ofOrder(orderId)).thenReturn(List.of(second, first));
        when(batches.nextToRelease(order)).thenReturn(Optional.of(new com.stockflow.order.internal.domain.DeliveryBatch(
                partner, 2, null, null, List.of())));

        service.release(orderId, WAREHOUSE, STAFF);

        assertThat(first.released()).isTrue();
        assertThat(second.released()).isTrue();
        assertThat(first.releasedAt()).isEqualTo(NOW).isEqualTo(second.releasedAt());
        var inOrder = org.mockito.Mockito.inOrder(records, cases);
        inOrder.verify(records).recordRelease(any(), any());
        inOrder.verify(cases, org.mockito.Mockito.times(2)).save(any());
    }

    private static DeliveryFailureCase riding(UUID orderId, UUID partner, String receipt, Instant decided) {
        var failure = DeliveryFailureCase.open(UUID.randomUUID(), orderId, UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), receipt, WAREHOUSE, DeliveryFailureReason.REFUSED, null,
                Map.of(UUID.randomUUID(), 4), List.of(), Instant.parse("2026-12-01T03:00:00Z"));
        failure.redeliver(new DeliveryFailureCase.Redelivery(RedeliveryMode.WITH_NEXT_BATCH, partner, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.ZERO, null, null), DeliveryFailureReason.REFUSED, "deliver", STAFF, decided);
        return failure;
    }
}
