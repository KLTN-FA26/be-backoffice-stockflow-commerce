package com.stockflow.inventory.internal.service;

import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.inventory.api.HeldOrders;
import com.stockflow.inventory.internal.domain.LocationId;
import com.stockflow.inventory.internal.domain.PutawayRanker;
import com.stockflow.inventory.internal.domain.StockPackage;
import com.stockflow.inventory.internal.domain.StockPackageId;
import com.stockflow.inventory.internal.domain.StockPackageRepository;
import com.stockflow.inventory.internal.domain.StockPackageStatus;
import com.stockflow.inventory.internal.domain.StockStatus;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery;
import com.stockflow.inventory.internal.repository.DispatchReturnQueries;
import com.stockflow.warehouse.api.PutawayCandidate;
import com.stockflow.warehouse.api.PutawaySource;
import com.stockflow.warehouse.api.PutawayTaskView;
import com.stockflow.warehouse.api.PutawayTasks;
import com.stockflow.warehouse.api.PutawayTripView;
import com.stockflow.warehouse.api.PutawayTrips;
import com.stockflow.warehouse.api.StorageLocationView;
import com.stockflow.warehouse.api.WarehouseService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.stockflow.inventory.internal.service.InventoryFixtures.NOW;
import static com.stockflow.inventory.internal.service.InventoryFixtures.codeOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WF-05 redelivery (team decision 2026-12-02) on the putaway trip: the orders ON_HOLD whose returned cartons wait in a
 * dispatch area are offered to the warehouse manager planning a trip, each carton marked by what a scan of it would do;
 * on the way, a carton's bin is chosen from the bins with room for it once every other carton's held space is counted.
 */
class PutawayTripRedeliveryTest {

    private static final UUID WAREHOUSE = UUID.randomUUID();
    private static final UUID MANAGER = UUID.randomUUID();
    private static final String DSP = "HCM-DSP01";
    private static final String BIN_A = "HCM-A01-1-A";
    private static final String BIN_B = "HCM-A01-1-B";

    private final PutawayTrips trips = mock(PutawayTrips.class);
    private final PutawayTasks tasks = mock(PutawayTasks.class);
    private final PutawayService putaway = mock(PutawayService.class);
    private final WarehouseService warehouses = mock(WarehouseService.class);
    private final StockPackageRepository stockPackages = mock(StockPackageRepository.class);
    private final BinOccupancyQuery occupancy = mock(BinOccupancyQuery.class);
    private final BinSuggestionInputs inputs = mock(BinSuggestionInputs.class);
    private final DispatchReturnQueries dispatchReturns = mock(DispatchReturnQueries.class);
    private final HeldOrders heldOrders = mock(HeldOrders.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<HeldOrders> provider = mock(ObjectProvider.class);
    private final PutawayTripService service = new PutawayTripService(trips, tasks, putaway, warehouses, stockPackages,
            occupancy, inputs, dispatchReturns, provider);

    {
        when(provider.getIfAvailable()).thenReturn(heldOrders);
        when(warehouses.findLocation(DSP)).thenReturn(Optional.of(new StorageLocationView(UUID.randomUUID(),
                StorageLocationView.Kind.AREA, WAREHOUSE, DSP, StorageLocationView.Status.ACTIVE,
                StorageLocationView.Status.ACTIVE, true, StorageLocationView.AreaType.DISPATCH, null)));
    }

    private static PutawayTaskView returnTask(UUID carton) {
        return new PutawayTaskView(UUID.randomUUID(), null, null, "CUP-12OZ", 24, carton, null, "PENDING",
                PutawaySource.CARRIER_RETURN);
    }

    private static DispatchReturnQueries.ReturnedCarton row(UUID carton, String lpn, UUID order, String number) {
        return new DispatchReturnQueries.ReturnedCarton(carton, lpn, "CUP-12OZ", "L1", 24, DSP, UUID.randomUUID(),
                order, number);
    }

    @Nested
    @DisplayName("the held orders to plan a trip from")
    class HeldOrdersOffered {

        private final UUID held = UUID.randomUUID();
        private final UUID delivered = UUID.randomUUID();
        private final UUID c1 = UUID.randomUUID();
        private final UUID c2 = UUID.randomUUID();
        private final UUID c3 = UUID.randomUUID();
        private final UUID c4 = UUID.randomUUID();
        private final PutawayTaskView t1 = returnTask(c1);
        private final PutawayTaskView t2 = returnTask(c2);
        private final PutawayTaskView t3 = returnTask(c3);
        private final PutawayTaskView t4 = returnTask(c4);
        private final UUID thisTrip = UUID.randomUUID();
        private final UUID anotherTrip = UUID.randomUUID();

        {
            PutawayTaskView receiptTask = new PutawayTaskView(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                    "CUP-12OZ", 24, UUID.randomUUID(), null, "PENDING");
            when(tasks.openTasks()).thenReturn(List.of(t1, t2, t3, t4, receiptTask));
            when(dispatchReturns.returnedCartons(anyCollection())).thenReturn(List.of(
                    row(c1, "LPN-1", held, "SO-1"), row(c2, "LPN-2", held, "SO-1"), row(c3, "LPN-3", held, "SO-1"),
                    row(c4, "LPN-4", delivered, "SO-2")));
            when(heldOrders.ordersOf(anyCollection())).thenReturn(Map.of(
                    held, new HeldOrders.HeldOrder(held, "SO-1", "ON_HOLD", "DELIVERY_FAILED"),
                    delivered, new HeldOrders.HeldOrder(delivered, "SO-2", "PARTIALLY_FULFILLED", null)));
            when(trips.openTripCarrying(t1.id())).thenReturn(Optional.empty());
            when(trips.openTripCarrying(t2.id())).thenReturn(Optional.of(thisTrip));
            when(trips.openTripCarrying(t3.id())).thenReturn(Optional.of(anotherTrip));
        }

        @Test
        @DisplayName("only orders ON_HOLD, each carton marked: ELIGIBLE, ON_THIS_TRIP (scanned already - not twice), "
                + "ON_ANOTHER_TRIP (scenarios 10-12)")
        void onlyHeldOrdersWithTheirCartons() {
            List<PutawayTripService.HeldOrderView> found = service.heldOrders(WAREHOUSE, thisTrip);

            assertThat(found).singleElement().satisfies(order -> {
                assertThat(order.orderNumber()).isEqualTo("SO-1");
                assertThat(order.status()).isEqualTo("ON_HOLD");
                assertThat(order.eligible()).isEqualTo(1);
                assertThat(order.onThisTrip()).isEqualTo(1);
                assertThat(order.locations()).containsExactly(DSP);
                assertThat(order.cartons()).extracting(PutawayTripService.HeldCartonView::lpn,
                        PutawayTripService.HeldCartonView::state).containsExactly(
                        org.assertj.core.groups.Tuple.tuple("LPN-1", "ELIGIBLE"),
                        org.assertj.core.groups.Tuple.tuple("LPN-2", "ON_THIS_TRIP"),
                        org.assertj.core.groups.Tuple.tuple("LPN-3", "ON_ANOTHER_TRIP"));
            });
        }

        @Test
        @DisplayName("scenario 13: cartons standing in another warehouse's dispatch area are not offered")
        void anotherWarehouseNotOffered() {
            assertThat(service.heldOrders(UUID.randomUUID(), thisTrip)).isEmpty();
        }

        @Test
        @DisplayName("scenario 7: an order whose goods are still on their way back - no carton received - is not "
                + "listed")
        void nothingReceivedNothingListed() {
            when(dispatchReturns.returnedCartons(anyCollection())).thenReturn(List.of());

            assertThat(service.heldOrders(WAREHOUSE, null)).isEmpty();
        }
    }

    @Nested
    @DisplayName("choosing a carton's bin on the way")
    class ChoosingABin {

        private final UUID tripId = UUID.randomUUID();
        private final StockPackageId carton = new StockPackageId(UUID.randomUUID());
        private final PutawayTaskView task = returnTask(carton.value());
        private final UUID binA = UUID.randomUUID();
        private final UUID binB = UUID.randomUUID();

        {
            PutawayTripView trip = new PutawayTripView(tripId, WAREHOUSE, MANAGER, "IN_PROGRESS", null, null, null,
                    null, null, null, NOW, NOW, null, null, List.of(new PutawayTripView.Carton(task.id(), "ON_CART",
                    binA, 1, true, NOW, null)), List.of());
            when(trips.lockForUpdate(tripId)).thenReturn(trip);
            when(trips.find(tripId)).thenReturn(Optional.of(trip));
            when(stockPackages.findByLpn("LPN-1")).thenReturn(Optional.of(new StockPackage(carton, "LPN-1",
                    new Sku("CUP-12OZ"), UUID.randomUUID(), UUID.randomUUID(), 24, NOW, new LocationId(DSP),
                    StockPackageStatus.IN_STOCK, StockStatus.AVAILABLE, UUID.randomUUID(), "L1", NOW, null, null,
                    List.of(), 0L)));
            when(tasks.openTaskOf(carton.value())).thenReturn(Optional.of(task));
            when(tasks.find(task.id())).thenReturn(Optional.of(task));
            when(putaway.lotOfTask(task)).thenReturn("L1");
            when(inputs.heldByTrips(WAREHOUSE, task.id())).thenReturn(List.of());
            when(warehouses.findLocation(BIN_A)).thenReturn(Optional.of(bin(binA, BIN_A)));
            when(warehouses.findLocation(BIN_B)).thenReturn(Optional.of(bin(binB, BIN_B)));
            when(warehouses.findLocation(binA)).thenReturn(Optional.of(bin(binA, BIN_A)));
            when(warehouses.putawayCandidate(eq(WAREHOUSE), any())).thenReturn(Optional.of(
                    new PutawayCandidate(binB, BIN_B, null, null)));
            when(trips.reassign(eq(tripId), eq(task.id()), any())).thenReturn(trip);
        }

        private StorageLocationView bin(UUID id, String code) {
            return new StorageLocationView(id, StorageLocationView.Kind.BIN, WAREHOUSE, code,
                    StorageLocationView.Status.ACTIVE, StorageLocationView.Status.ACTIVE, true);
        }

        private void ranked(String... codes) {
            when(putaway.suggest(eq(WAREHOUSE), eq(task), eq("L1"), any())).thenReturn(java.util.Arrays.stream(codes)
                    .map(code -> new PutawayRanker.Suggestion(code, PutawayRanker.Reason.EMPTY,
                            new BigDecimal("0.150"), null)).toList());
        }

        @Test
        @DisplayName("a bin the ranking offers it now: the hold moves there")
        void offeredBinAssigned() {
            ranked(BIN_A, BIN_B);

            service.assignBin(tripId, "LPN-1", BIN_B, MANAGER);

            verify(trips).reassign(tripId, task.id(), binB);
        }

        @Test
        @DisplayName("scenario 17/18: a bin with no room once the other cartons' holds count is refused "
                + "LOCATION_CAPACITY_EXCEEDED, and nothing moves")
        void fullBinRefused() {
            ranked(BIN_A);

            assertThat(codeOf(() -> service.assignBin(tripId, "LPN-1", BIN_B, MANAGER)))
                    .isEqualTo(ErrorCode.LOCATION_CAPACITY_EXCEEDED);
            verify(trips, never()).reassign(any(), any(), any());
        }

        @Test
        @DisplayName("only the trip's own clerk chooses")
        void notYours() {
            ranked(BIN_A, BIN_B);

            assertThat(codeOf(() -> service.assignBin(tripId, "LPN-1", BIN_B, UUID.randomUUID())))
                    .isEqualTo(ErrorCode.PUTAWAY_TRIP_NOT_YOURS);
        }

        @Test
        @DisplayName("bin options: the assigned bin first-class, each with what is free in it for this carton (m³)")
        void binOptions() {
            ranked(BIN_A, BIN_B);
            when(stockPackages.findAllById(anyCollection())).thenReturn(List.of(new StockPackage(carton, "LPN-1",
                    new Sku("CUP-12OZ"), UUID.randomUUID(), UUID.randomUUID(), 24, NOW, new LocationId(DSP),
                    StockPackageStatus.IN_STOCK, StockStatus.AVAILABLE, UUID.randomUUID(), "L1", NOW, null, null,
                    List.of(), 0L)));
            when(occupancy.loadsOf(anyCollection())).thenReturn(Map.of(carton.value(),
                    new BinOccupancyQuery.CartonLoad("CUP-12OZ", "L1", 24, new BigDecimal("0.036"), null)));

            List<PutawayTripService.CartonBinOptions> options = service.binOptions(tripId);

            assertThat(options).singleElement().satisfies(c -> {
                assertThat(c.lpn()).isEqualTo("LPN-1");
                assertThat(c.assignedLocationCode()).isEqualTo(BIN_A);
                assertThat(c.cartonVolumeM3()).isEqualByComparingTo("0.036");
                assertThat(c.options()).extracting(PutawayTripService.BinOption::locationCode,
                        PutawayTripService.BinOption::assigned).containsExactly(
                        org.assertj.core.groups.Tuple.tuple(BIN_A, true),
                        org.assertj.core.groups.Tuple.tuple(BIN_B, false));
                assertThat(c.options().get(0).freeVolumeM3()).isEqualByComparingTo("0.150");
            });
        }
    }

    @SuppressWarnings("unused")
    private static Instant at() {
        return NOW;
    }
}
