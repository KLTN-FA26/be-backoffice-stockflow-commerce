package com.stockflow.order.internal.service;

import com.stockflow.common.storage.FileTransfers;
import com.stockflow.inventory.api.CartonReturns;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.ReturnRequest;
import com.stockflow.order.internal.domain.ReturnRequestRepository;
import com.stockflow.order.internal.repository.ReturnRequestSearch;
import com.stockflow.warehouse.api.WarehouseService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The warehouse a return's goods come back to is its order's, read for a whole page in one call - never one order at a
 * time - and an empty page reads nothing.
 */
class ReturnWarehouseIdsTest {

    private final OrderRepository orders = mock(OrderRepository.class);
    private final ReturnRequestQueries queries = new ReturnRequestQueries(mock(ReturnRequestRepository.class),
            mock(ReturnRequestSearch.class), mock(FileTransfers.class), mock(ReturnWarehouseScope.class),
            mock(CartonReturns.class));

    {
        queries.returnWarehouses(orders, mock(WarehouseService.class));
    }

    @Test
    @DisplayName("a page's orders are asked once, and an order with no warehouse is simply absent")
    void onePageOneCall() {
        UUID shipped = UUID.randomUUID();
        UUID neverLeft = UUID.randomUUID();
        UUID warehouse = UUID.randomUUID();
        when(orders.warehouseIdsOf(List.of(shipped, neverLeft))).thenReturn(Map.of(shipped, warehouse));

        Map<UUID, UUID> found = queries.returnWarehouseIds(List.of(shipped, neverLeft));

        assertThat(found).containsExactly(Map.entry(shipped, warehouse));
        verify(orders).warehouseIdsOf(List.of(shipped, neverLeft));
    }

    @Test
    @DisplayName("an empty page reads nothing")
    void emptyPage() {
        assertThat(queries.returnWarehouseIds(List.of())).isEmpty();
        verify(orders, never()).warehouseIdsOf(any());
    }

    @Test
    @DisplayName("one return: its order's warehouse, or null when the order never left one")
    void oneReturn() {
        ReturnRequest request = mock(ReturnRequest.class);
        UUID order = UUID.randomUUID();
        when(request.orderId()).thenReturn(order);
        when(orders.warehouseIdsOf(List.of(order))).thenReturn(Map.of());

        assertThat(queries.returnWarehouseId(request)).isNull();
    }
}
