package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.DeliverableOffers;
import com.stockflow.order.internal.domain.Quote;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;

import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * What a quote needs since the shipping fee plan of 2026-12-01 to be sent and converted, for the unit tests of the
 * quote service ({@link DeliverableOffers}), and a warehouse service that knows the origin warehouse. The budget
 * estimate a send must match is the snapshots mock's: its {@code requireEstimateMatches} does nothing unless a test says
 * otherwise.
 */
final class QuoteFreightFixtures {

    static final UUID ADDRESS_ID = DeliverableOffers.ADDRESS_ID;
    static final UUID WAREHOUSE_ID = DeliverableOffers.WAREHOUSE_ID;

    private QuoteFreightFixtures() {
    }

    /** A warehouse service that knows every warehouse as an active one. */
    static WarehouseService activeWarehouses() {
        WarehouseService warehouses = mock(WarehouseService.class);
        lenient().when(warehouses.findWarehouse(any())).thenAnswer(call -> Optional.of(new WarehouseView(
                call.getArgument(0), "WH", "Kho HCM", "1 Kho", true)));
        return warehouses;
    }

    static Quote.Offer deliverable(Quote.Offer offer) {
        return DeliverableOffers.of(offer);
    }
}
