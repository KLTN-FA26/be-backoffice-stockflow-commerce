package com.stockflow.inventory.internal.service;

import com.stockflow.common.domain.Sku;
import com.stockflow.inventory.internal.domain.CycleCountRepository;
import com.stockflow.inventory.internal.domain.LocationDirectory;
import com.stockflow.inventory.internal.domain.LocationId;
import com.stockflow.inventory.internal.domain.StockAllocator;
import com.stockflow.inventory.internal.domain.StockPackage;
import com.stockflow.inventory.internal.domain.StockPackageId;
import com.stockflow.inventory.internal.domain.StockPackageRepository;
import com.stockflow.inventory.internal.domain.StockPackageStatus;
import com.stockflow.inventory.internal.domain.StockStatus;
import com.stockflow.inventory.internal.repository.DispatchReturnQueries;
import com.stockflow.warehouse.api.PutawaySource;
import com.stockflow.warehouse.api.PutawayTaskView;
import com.stockflow.warehouse.api.PutawayTasks;
import com.stockflow.warehouse.api.PutawayTrips;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.stockflow.inventory.internal.service.InventoryFixtures.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * WF-05 redelivery (team decision 2026-12-02): the cartons that came back for an order and wait in a dispatch area are
 * that order's to deliver again straight from there - in the warehouse asked, held for nobody yet, not being put away
 * on somebody's cart, not frozen by a recount. Everything else is left to the bins.
 */
class OwnReturnedCartonsTest {

    private static final UUID ORDER = UUID.randomUUID();
    private static final Sku CUPS = new Sku("CUP-12OZ");

    private final DispatchReturnQueries queries = mock(DispatchReturnQueries.class);
    private final StockPackageRepository stockPackages = mock(StockPackageRepository.class);
    private final LocationDirectory locations = mock(LocationDirectory.class);
    private final CycleCountRepository cycleCounts = mock(CycleCountRepository.class);
    private final PutawayTasks tasks = mock(PutawayTasks.class);
    private final PutawayTrips trips = mock(PutawayTrips.class);
    private final OwnReturnedCartons own = new OwnReturnedCartons(queries, stockPackages, locations, cycleCounts,
            tasks, trips);

    private static StockPackage carton(String lpn, String location, Sku sku) {
        return new StockPackage(new StockPackageId(UUID.randomUUID()), lpn, sku, UUID.randomUUID(), UUID.randomUUID(),
                24, NOW, new LocationId(location), StockPackageStatus.IN_STOCK, StockStatus.AVAILABLE,
                UUID.randomUUID(), "L1", NOW, null, null, List.of(), 0L);
    }

    @Test
    @DisplayName("only cartons in a dispatch area of the warehouse, of the SKU, not on a putaway cart")
    void onlyWhatWaitsAtDispatch() {
        StockPackage atDispatch = carton("LPN-1", "HCM-DSP01", CUPS);
        StockPackage inBin = carton("LPN-2", "HCM-A01-1-A", CUPS);
        StockPackage otherWarehouse = carton("LPN-3", "HN-DSP01", CUPS);
        StockPackage otherSku = carton("LPN-4", "HCM-DSP01", new Sku("LID-90"));
        StockPackage onCart = carton("LPN-5", "HCM-DSP01", CUPS);
        List<StockPackage> all = List.of(atDispatch, inBin, otherWarehouse, otherSku, onCart);
        when(queries.returnedFor(ORDER)).thenReturn(all.stream().map(c -> c.id().value()).toList());
        when(stockPackages.findAllById(anyCollection())).thenReturn(all);
        when(locations.isDispatchArea(any())).thenAnswer(call ->
                ((LocationId) call.getArgument(0)).code().contains("DSP"));
        when(cycleCounts.frozen(any())).thenReturn(List.of());
        when(tasks.openTaskOf(any())).thenReturn(Optional.empty());
        PutawayTaskView loaded = new PutawayTaskView(UUID.randomUUID(), null, null, "CUP-12OZ", 24,
                onCart.id().value(), null, "PENDING", PutawaySource.CARRIER_RETURN);
        when(tasks.openTaskOf(onCart.id().value())).thenReturn(Optional.of(loaded));
        when(trips.openTripCarrying(loaded.id())).thenReturn(Optional.of(UUID.randomUUID()));

        List<StockAllocator.Candidate> found = own.candidates(ORDER, CUPS, "HCM");

        assertThat(found).extracting(c -> c.stockPackageId()).containsExactly(atDispatch.id());
        assertThat(own.lpnsAtDispatch(ORDER, List.of("LPN-1", "LPN-2", "LPN-4"))).containsExactlyInAnyOrder(
                "LPN-1", "LPN-4");
    }

    @Test
    @DisplayName("nothing came back for the order: nothing read")
    void nothingCameBack() {
        when(queries.returnedFor(ORDER)).thenReturn(List.of());

        assertThat(own.candidates(ORDER, CUPS, "HCM")).isEmpty();
    }
}
