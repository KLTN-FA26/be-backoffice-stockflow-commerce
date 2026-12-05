package com.stockflow.inventory.internal.service;

import com.stockflow.inventory.api.BlindCountQueries;
import com.stockflow.inventory.internal.domain.BinPacker;
import com.stockflow.inventory.internal.domain.CartonFit;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery.CartonIn;
import com.stockflow.inventory.internal.repository.BinOccupancyQuery.CartonLoad;
import com.stockflow.inventory.internal.service.BinPackingService.BinPackingView;
import com.stockflow.warehouse.api.BinCapacity;
import com.stockflow.warehouse.api.BinSize;
import com.stockflow.warehouse.api.StorageLocationView;
import com.stockflow.warehouse.api.WarehouseCapacities;
import com.stockflow.warehouse.api.WarehouseService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link BinPackingService#ofWarehouse} / {@link BinPackingService#ofShelf} (owner request 2026-12-05): every bin of a
 * warehouse or a shelf in one read per kind of fact, each bin packed as {@link BinPackingService#ofBin} packs it, and a
 * bin under a blind count read empty (kltn-docs 20 BR-07). The reads are mocked, the packer is the real one.
 */
class BinPackingServiceBatchTest {

    private static final UUID WAREHOUSE = UUID.randomUUID();
    private static final CartonFit.Carton CARTON =
            new CartonFit.Carton(new BigDecimal("40"), new BigDecimal("30"), new BigDecimal("30"), true);
    private static final BinSize SIZE = new BinSize(new BigDecimal("1.0"), new BigDecimal("0.8"), new BigDecimal("1.0"));

    private final WarehouseService warehouses = mock(WarehouseService.class);
    private final WarehouseCapacities capacities = mock(WarehouseCapacities.class);
    private final BinOccupancyQuery occupancy = mock(BinOccupancyQuery.class);
    private final BinSuggestionInputs inputs = mock(BinSuggestionInputs.class);
    private final BlindCountQueries blindCounts = mock(BlindCountQueries.class);
    private final BinPackingService service = new BinPackingService(warehouses, capacities, occupancy, inputs,
            mock(PutawayService.class), blindCounts);

    /** Bins B0..B(n-1) on shelf A01 plus an empty E1 on shelf A02; bin i holds i+1 cartons. */
    private Map<String, List<UUID>> warehouseOf(int bins) {
        when(inputs.packer()).thenReturn(new BinPacker(10));
        List<BinCapacity> capacityRows = new ArrayList<>();
        List<StorageLocationView> locations = new ArrayList<>();
        List<CartonIn> standing = new ArrayList<>();
        Map<UUID, CartonLoad> loads = new HashMap<>();
        Map<String, List<UUID>> cartonsByBin = new HashMap<>();
        for (int i = 0; i < bins; i++) {
            String code = "HCM-A01-1-0" + i;
            capacityRows.add(new BinCapacity(code, "A01", null, null, "ACTIVE", true));
            locations.add(bin(code));
            List<UUID> ids = new ArrayList<>();
            for (int c = 0; c <= i; c++) {
                UUID id = UUID.randomUUID();
                ids.add(id);
                standing.add(new CartonIn(code, id, UUID.randomUUID(), "LPN-" + i + "-" + c, CARTON));
                loads.put(id, new CartonLoad("SKU1", "LOT1", 10, new BigDecimal("0.036"), new BigDecimal("2"),
                        "LPN-" + i + "-" + c, CARTON));
            }
            cartonsByBin.put(code, ids);
        }
        capacityRows.add(new BinCapacity("HCM-A02-1-01", "A02", null, null, "ACTIVE", true));
        locations.add(bin("HCM-A02-1-01"));
        when(capacities.binsOf(WAREHOUSE)).thenReturn(capacityRows);
        when(warehouses.findLocations(anyCollection())).thenAnswer(call -> {
            java.util.Collection<?> codes = call.getArgument(0);
            return locations.stream().filter(l -> codes.contains(l.locationCode())).toList();
        });
        when(occupancy.cartonsIn(anyList())).thenAnswer(call -> {
            List<?> codes = call.getArgument(0);
            return standing.stream().filter(c -> codes.contains(c.locationCode())).toList();
        });
        when(occupancy.loadsOf(anyCollection())).thenReturn(loads);
        when(inputs.heldByTrips(WAREHOUSE, null)).thenReturn(List.of());
        when(blindCounts.hiddenFromCaller(anyCollection())).thenReturn(Set.of());
        return cartonsByBin;
    }

    private static StorageLocationView bin(String code) {
        return new StorageLocationView(UUID.randomUUID(), StorageLocationView.Kind.BIN, WAREHOUSE, code,
                StorageLocationView.Status.ACTIVE, StorageLocationView.Status.ACTIVE, true, null, SIZE);
    }

    @Test
    @DisplayName("a warehouse of five bins is read with each kind of fact asked once, as one of one bin is")
    void readsDoNotGrowWithTheBins() {
        for (int bins : new int[] {1, 5}) {
            org.mockito.Mockito.clearInvocations(capacities, warehouses, occupancy, inputs, blindCounts);
            warehouseOf(bins);

            List<BinPackingView> views = service.ofWarehouse(WAREHOUSE);

            assertThat(views).hasSize(bins);
            verify(capacities, times(1)).binsOf(WAREHOUSE);
            verify(warehouses, times(1)).findLocations(anyCollection());
            verify(occupancy, times(1)).cartonsIn(anyList());
            verify(occupancy, times(1)).loadsOf(anyCollection());
            verify(inputs, times(1)).heldByTrips(WAREHOUSE, null);
            verify(blindCounts, times(1)).hiddenFromCaller(anyCollection());
            verify(warehouses, never()).findLocation(any(String.class));
        }
    }

    @Test
    @DisplayName("a bin with a carton under a blind count comes back empty, countHidden, and the others whole")
    void aCountedBinIsReadEmpty() {
        Map<String, List<UUID>> cartons = warehouseOf(3);
        when(blindCounts.hiddenFromCaller(anyCollection())).thenReturn(Set.of(cartons.get("HCM-A01-1-01").get(0)));

        Map<String, BinPackingView> views = new HashMap<>();
        service.ofWarehouse(WAREHOUSE).forEach(v -> views.put(v.locationCode(), v));

        BinPackingView counted = views.get("HCM-A01-1-01");
        assertThat(counted.countHidden()).isTrue();
        assertThat(counted.placed()).isEmpty();
        assertThat(counted.left()).isEmpty();
        assertThat(counted.fillPercent()).isNull();
        assertThat(views.get("HCM-A01-1-00").countHidden()).isFalse();
        assertThat(views.get("HCM-A01-1-02").placed()).hasSize(3);
    }

    @Test
    @DisplayName("the warehouse leaves an empty bin out; the shelf keeps it, and keeps only its own bins")
    void emptyBinsOnlyOnTheShelf() {
        warehouseOf(2);

        assertThat(service.ofWarehouse(WAREHOUSE)).extracting(BinPackingView::locationCode)
                .containsExactly("HCM-A01-1-00", "HCM-A01-1-01");
        assertThat(service.ofShelf(WAREHOUSE, "a02")).extracting(BinPackingView::locationCode)
                .containsExactly("HCM-A02-1-01");
        assertThat(service.ofShelf(WAREHOUSE, "A01")).hasSize(2);
        assertThat(service.ofShelf(WAREHOUSE, "ZZ9")).isEmpty();
    }

    @Test
    @DisplayName("a bin read with its warehouse is packed exactly as the bin read alone")
    void sameAsTheBinAlone() {
        warehouseOf(3);
        String code = "HCM-A01-1-02";
        when(warehouses.findLocation(code)).thenReturn(Optional.of(bin(code)));
        when(inputs.heldByTrips(any(), any())).thenReturn(List.of());

        BinPackingView alone = service.ofBin(code);
        BinPackingView batched = service.ofWarehouse(WAREHOUSE).stream()
                .filter(v -> v.locationCode().equals(code)).findFirst().orElseThrow();

        assertThat(alone.placed()).hasSize(3);
        assertThat(batched.placed()).isEqualTo(alone.placed());
        assertThat(batched.fillPercent()).isEqualByComparingTo(alone.fillPercent());
    }

    @Test
    @DisplayName("a bin read alone under a blind count is read empty too, so it does not tell what the map hid")
    void aCountedBinReadAloneIsEmpty() {
        Map<String, List<UUID>> cartons = warehouseOf(2);
        String code = "HCM-A01-1-01";
        when(warehouses.findLocation(code)).thenReturn(Optional.of(bin(code)));
        when(blindCounts.hiddenFromCaller(anyCollection())).thenReturn(Set.of(cartons.get(code).get(1)));

        BinPackingView alone = service.ofBin(code);

        assertThat(alone.countHidden()).isTrue();
        assertThat(alone.placed()).isEmpty();
        assertThat(alone.left()).isEmpty();
        assertThat(alone.fillPercent()).isNull();
        verify(inputs, never()).heldByTrips(any(), any());
    }
}
