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
 * WF-05 redelivery spec A9 (D58 (3)(a)): while goods delivered again on a trip of their own are released and not
 * handed over, the order's next batch is not released ({@code DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT}); one riding with
 * the next batch does not stop it this way (that batch went with it).
 */
class OrderReleaseRedeliveryTest {

    private final OrderRepository repository = mock(OrderRepository.class);
    private final WarehouseDirectory warehouses = mock(WarehouseDirectory.class);
    private final OrderStockAllocation allocation = mock(OrderStockAllocation.class);
    private final DeliveryFailureCases cases = mock(DeliveryFailureCases.class);
    private final DeliveryBatchService batches = mock(DeliveryBatchService.class);
    private final OrderReleaseService service = new OrderReleaseService(repository, warehouses,
            mock(OrderEventPublisher.class), mock(OrderService.class), Clock.fixed(NOW, ZoneOffset.UTC),
            mock(PaymentService.class), allocation, mock(ShippingWarehouseService.class), batches,
            mock(DeliveryBatchRecords.class), cases);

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
    @DisplayName("A redelivery riding with the next batch is not an own trip: the release goes on to the batch rules")
    void aRideWithTheNextBatchIsNotRefusedAsInFlight() {
        Order order = OrderFixtures.confirmed();
        when(repository.findByIdForUpdate(order.id())).thenReturn(Optional.of(order));
        when(warehouses.codeOf(WAREHOUSE)).thenReturn(Optional.of("HCM"));
        when(cases.ofOrder(order.id().value())).thenReturn(List.of(released(order, RedeliveryMode.WITH_NEXT_BATCH)));

        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(
                () -> service.release(order.id().value(), WAREHOUSE, STAFF));
        assertThat(thrown instanceof com.stockflow.common.error.BusinessException e
                && e.errorCode() == ErrorCode.DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT).isFalse();
    }
}
