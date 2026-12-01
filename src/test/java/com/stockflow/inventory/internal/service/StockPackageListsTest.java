package com.stockflow.inventory.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.inventory.internal.domain.LocationDirectory;
import com.stockflow.inventory.internal.domain.LocationId;
import com.stockflow.inventory.internal.domain.StockPackageBalance;
import com.stockflow.inventory.internal.domain.StockPackageStatus;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which cartons an LPN list names: by LPN as the labels do, or every live carton at one location, page by page. */
class StockPackageListsTest {

    private final StockPackageLabels labels = mock(StockPackageLabels.class);
    private final StockPackageLookup lookup = mock(StockPackageLookup.class);
    private final LocationDirectory locations = mock(LocationDirectory.class);
    private final StockPackageLists lists = new StockPackageLists(labels, lookup, locations);

    private static StockPackageBalance carton(String lpn) {
        return new StockPackageBalance(UUID.randomUUID(), lpn, "LYG12-MOC-01", "cái", 500, null, "RCV01",
                StockPackageStatus.RECEIVING, null, 0, 0, null, null, null);
    }

    private static PageResponse<StockPackageBalance> page(int number, boolean hasNext, String... lpns) {
        return page(number, hasNext, 3, lpns);
    }

    private static PageResponse<StockPackageBalance> page(int number, boolean hasNext, long total, String... lpns) {
        List<StockPackageBalance> items = java.util.Arrays.stream(lpns).map(StockPackageListsTest::carton).toList();
        return new PageResponse<>(items, number, 200, total, (int) Math.ceil(total / 200.0), hasNext, number > 0);
    }

    @Test
    void cartonsNamedByLpnAreReadAsTheLabelsReadThem() {
        List<String> lpns = List.of("LPN-20261201-000001");
        lists.listFor(null, lpns);
        verify(labels).sheetFor(null, lpns);
        verify(lookup, never()).cartons(any());
    }

    @Test
    void aLocationNamesEveryLiveCartonStandingThereAcrossPagesInAnyCase() {
        when(locations.stateOf(new LocationId("RCV01"))).thenReturn(LocationDirectory.LocationState.USABLE);
        when(lookup.cartons(argThat(query -> query != null && query.page() == 0)))
                .thenReturn(page(0, true, "LPN-1", "LPN-2"));
        when(lookup.cartons(argThat(query -> query != null && query.page() == 1)))
                .thenReturn(page(1, false, "LPN-3"));

        lists.listFor(" rcv01 ", null);

        ArgumentCaptor<StockPackageLookup.CartonQuery> query = ArgumentCaptor.forClass(StockPackageLookup.CartonQuery.class);
        verify(lookup, org.mockito.Mockito.times(2)).cartons(query.capture());
        assertThat(query.getAllValues()).allSatisfy(asked -> {
            assertThat(asked.location()).isEqualTo("RCV01");
            // No status asked: the lookup's default, the live cartons (RECEIVING, IN_STOCK).
            assertThat(asked.statuses()).isNull();
        });
        verify(labels).sheetFor(isNull(), eq(List.of("LPN-1", "LPN-2", "LPN-3")));
    }

    @Test
    void anOversizedLocationIsRefusedOnItsFirstPageWithItsRealCount() {
        when(locations.stateOf(new LocationId("RCV01"))).thenReturn(LocationDirectory.LocationState.USABLE);
        String[] full = IntStream.range(0, 200).mapToObj(i -> "LPN-" + i).toArray(String[]::new);
        when(lookup.cartons(any())).thenReturn(page(0, true, 2000, full));

        assertThatThrownBy(() -> lists.listFor("RCV01", null))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.STOCK_PACKAGE_LABELS_TOO_MANY);
                    assertThat(ex.getMessage()).contains("2000 cartons at RCV01");
                });
        verify(lookup, org.mockito.Mockito.times(1)).cartons(any());
        verify(labels, never()).sheetFor(any(), any());
    }

    @Test
    void anUnknownLocationIsNotFoundRatherThanAnEmptyList() {
        when(locations.stateOf(new LocationId("RCV99"))).thenReturn(LocationDirectory.LocationState.UNKNOWN);

        assertThatThrownBy(() -> lists.listFor("RCV99", null))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.LOCATION_NOT_FOUND));
        verify(lookup, never()).cartons(any());
    }
}
