package com.stockflow.inventory.internal.service;

import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.inventory.internal.domain.LocationId;
import com.stockflow.inventory.internal.domain.PutawayRanker;
import com.stockflow.inventory.internal.domain.StockPackage;
import com.stockflow.inventory.internal.domain.StockPackageId;
import com.stockflow.inventory.internal.domain.StockPackageRepository;
import com.stockflow.inventory.internal.domain.StockPackageStatus;
import com.stockflow.inventory.internal.domain.StockStatus;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery;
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
 * The putaway trip's execution screen (05 §4.5, 2026-12-02): on the way, a carton's bin is chosen from the bins with room
 * for it once every other carton's held space is counted. (The held orders offered for a trip went with the carrier
 * return's putaway, 2026-12-03: such goods are never put away.)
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
    private final PutawayTripService service = new PutawayTripService(trips, tasks, putaway, warehouses, stockPackages,
            occupancy, inputs);

    {
        when(warehouses.findLocation(DSP)).thenReturn(Optional.of(new StorageLocationView(UUID.randomUUID(),
                StorageLocationView.Kind.AREA, WAREHOUSE, DSP, StorageLocationView.Status.ACTIVE,
                StorageLocationView.Status.ACTIVE, true, StorageLocationView.AreaType.DISPATCH, null)));
    }

    private static PutawayTaskView returnTask(UUID carton) {
        return new PutawayTaskView(UUID.randomUUID(), null, null, "CUP-12OZ", 24, carton, null, "PENDING",
                PutawaySource.QUARANTINE_RELEASE);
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
                    new BinOccupancyQuery.CartonLoad("CUP-12OZ", "L1", 24, new BigDecimal("0.036"), null,
                            "LPN-1", com.stockflow.inventory.internal.domain.CartonFit.Carton.UNMEASURED)));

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
