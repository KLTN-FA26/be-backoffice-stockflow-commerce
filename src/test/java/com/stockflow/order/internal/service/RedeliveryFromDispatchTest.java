package com.stockflow.order.internal.service;

import com.stockflow.inventory.api.CartonReturns;
import com.stockflow.inventory.api.HoldStockCommand;
import com.stockflow.inventory.api.HoldStockResult;
import com.stockflow.inventory.api.InventoryService;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.internal.domain.DeliveryBatchRecords;
import com.stockflow.order.internal.domain.DeliveryFailureCase;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.RedeliveryMode;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.stockflow.order.internal.service.OrderFixtures.NOW;
import static com.stockflow.order.internal.service.OrderFixtures.STAFF;
import static com.stockflow.order.internal.service.OrderFixtures.WAREHOUSE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WF-05 redelivery (team decision 2026-12-02): the cartons that came back wait in the dispatch area they left from, and
 * putting them away is optional. A redelivery therefore takes them straight from there: no other stock is held in their
 * place while they wait, and at its release they are held for it - counting as available to that hold only - and
 * allocated in the same transaction (inventory prefers them over every bin).
 */
class RedeliveryFromDispatchTest {

    private final OrderRepository orders = mock(OrderRepository.class);
    private final InventoryService inventory = mock(InventoryService.class);
    private final WarehouseDirectory warehouses = mock(WarehouseDirectory.class);
    private final DeliveryFailureCases cases = mock(DeliveryFailureCases.class);
    private final CartonReturns cartonReturns = mock(CartonReturns.class);
    private final ShippingWarehouseService service = new ShippingWarehouseService(orders, inventory, warehouses,
            mock(com.stockflow.order.internal.domain.SalesContractRepository.class), Clock.fixed(NOW, ZoneOffset.UTC),
            mock(org.springframework.transaction.PlatformTransactionManager.class),
            mock(com.stockflow.order.internal.domain.ProductionOrderRepository.class), mock(DeliveryBatchRecords.class),
            cases, mock(WarehouseCapacityService.class),
            mock(org.springframework.context.ApplicationEventPublisher.class), cartonReturns,
            mock(WarehousePrintCapability.class), mock(com.stockflow.product.api.CustomerSkus.class),
            mock(PlateSetService.class), mock(com.stockflow.order.internal.domain.WorkshopRepository.class));

    private final Order order = OrderFixtures.confirmed();
    private final OrderLine cups = order.lines().get(0);
    private final int perCarton = cups.unitsPerCarton() == null || cups.unitsPerCarton() < 1 ? 1
            : cups.unitsPerCarton();

    {
        when(warehouses.codeOf(WAREHOUSE)).thenReturn(Optional.of("HCM"));
        when(cases.holdsOf(any())).thenReturn(List.of());
        when(inventory.holds(anyCollection())).thenReturn(List.of());
    }

    /** A case of two cartons of cups, decided to be delivered again on a trip of its own. */
    private DeliveryFailureCase decided() {
        DeliveryFailureCase failure = DeliveryFailureCase.open(UUID.randomUUID(), order.id().value(),
                UUID.randomUUID(), null, UUID.randomUUID(), "RR-9", WAREHOUSE, DeliveryFailureReason.CUSTOMER_ABSENT,
                null, Map.of(cups.id(), 2 * perCarton), List.of(
                        new DeliveryFailureCase.Carton("LPN-A", cups.sku().code(), "L1", perCarton, null),
                        new DeliveryFailureCase.Carton("LPN-B", cups.sku().code(), "L1", perCarton, null)), NOW);
        failure.redeliver(new DeliveryFailureCase.Redelivery(RedeliveryMode.OWN_TRIP, null, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.ZERO), DeliveryFailureReason.CUSTOMER_ABSENT, "deliver", STAFF, NOW);
        when(cases.ofOrder(order.id().value())).thenReturn(List.of(failure));
        return failure;
    }

    @Test
    @DisplayName("decided, its cartons waiting at the dispatch area: no other stock is held in their place")
    void noSubstituteWhileTheyWaitAtDispatch() {
        decided();
        when(cartonReturns.atDispatchFor(eq(order.id().value()), anyCollection()))
                .thenReturn(Set.of("LPN-A", "LPN-B"));

        assertThat(service.holdReturnedGoods(order)).isFalse();
        verify(inventory, never()).holdAtWarehouse(any());
    }

    @Test
    @DisplayName("one carton put away, one still at dispatch: only what waits in a bin is held before the release")
    void onlyTheRestIsHeldBeforeTheRelease() {
        decided();
        when(cartonReturns.atDispatchFor(eq(order.id().value()), anyCollection())).thenReturn(Set.of("LPN-B"));
        when(inventory.holdAtWarehouse(any())).thenReturn(new HoldStockResult(order.id().value(),
                cups.sku().code(), "HCM", 1, List.of(UUID.randomUUID())));

        service.holdReturnedGoods(order);

        ArgumentCaptor<HoldStockCommand> hold = ArgumentCaptor.forClass(HoldStockCommand.class);
        verify(inventory).holdAtWarehouse(hold.capture());
        assertThat(hold.getValue().cartons()).isEqualTo(1);
        assertThat(hold.getValue().ownReturns()).isFalse();
    }

    @Test
    @DisplayName("at the release: the cartons waiting at dispatch are held for the redelivery itself, counting its own "
            + "returns as available - and recorded on the case, so the release finds them held")
    void releaseHoldsItsOwnCartonsAtDispatch() {
        DeliveryFailureCase failure = decided();
        when(cartonReturns.atDispatchFor(eq(order.id().value()), anyCollection()))
                .thenReturn(Set.of("LPN-A", "LPN-B"));
        UUID reservation = UUID.randomUUID();
        when(inventory.holdAtWarehouse(any())).thenReturn(new HoldStockResult(order.id().value(),
                cups.sku().code(), "HCM", 2, List.of(reservation)));

        assertThat(service.holdOwnReturnsForRelease(order, failure)).isTrue();

        ArgumentCaptor<HoldStockCommand> hold = ArgumentCaptor.forClass(HoldStockCommand.class);
        verify(inventory).holdAtWarehouse(hold.capture());
        assertThat(hold.getValue().ownReturns()).isTrue();
        assertThat(hold.getValue().cartons()).isEqualTo(2);
        assertThat(hold.getValue().warehouseCode()).isEqualTo("HCM");
        verify(cases).recordHolds(failure.id(), cups.id(), List.of(reservation));
    }

    @Test
    @DisplayName("at the release, nothing waiting at dispatch (all put away): nothing is held this way")
    void nothingAtDispatchNothingHeld() {
        DeliveryFailureCase failure = decided();
        when(cartonReturns.atDispatchFor(eq(order.id().value()), anyCollection())).thenReturn(Set.of());

        assertThat(service.holdOwnReturnsForRelease(order, failure)).isFalse();
        verify(inventory, never()).holdAtWarehouse(any());
    }

    @Test
    @DisplayName("2026-12-03: every carton still waiting at the dispatch area - the redelivery skips picking")
    void allAtDispatchSkipsPicking() {
        DeliveryFailureCase failure = decided();
        when(cartonReturns.atDispatchFor(eq(order.id().value()), anyCollection()))
                .thenReturn(Set.of("LPN-A", "LPN-B"));

        assertThat(service.allReturnedAtDispatch(order, failure)).isTrue();
    }

    @Test
    @DisplayName("2026-12-03: one carton put away into a bin - picked as before, not straight to the carton check")
    void oneCartonPutAwayIsPicked() {
        DeliveryFailureCase failure = decided();
        when(cartonReturns.atDispatchFor(eq(order.id().value()), anyCollection())).thenReturn(Set.of("LPN-B"));

        assertThat(service.allReturnedAtDispatch(order, failure)).isFalse();
    }
}
