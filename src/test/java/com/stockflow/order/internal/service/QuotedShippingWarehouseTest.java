package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.order.internal.repository.QuoteSearch;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Owner decision 2026-12-06: the order just confirmed ships from its quote's warehouse - and when the quote gives no
 * warehouse that can be chosen, or nobody to choose it in the name of, nothing is chosen and Sales choose by hand.
 */
class QuotedShippingWarehouseTest {

    private static final UUID ORDER = UUID.randomUUID();
    private static final UUID QUOTE = UUID.randomUUID();
    private static final WarehouseDirectory.Warehouse HCM = new WarehouseDirectory.Warehouse(UUID.randomUUID(), "HCM",
            "Kho Hồ Chí Minh");
    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID DRAFTER = UUID.randomUUID();
    private static final UUID SENDER = UUID.randomUUID();

    private final QuoteSearch quotes = mock(QuoteSearch.class);
    private final WarehouseDirectory warehouses = mock(WarehouseDirectory.class);
    private final ShippingWarehouseService shippingWarehouses = mock(ShippingWarehouseService.class);
    private final com.stockflow.order.internal.domain.OrderRepository orders =
            mock(com.stockflow.order.internal.domain.OrderRepository.class);
    private final com.stockflow.order.internal.domain.PricingRequestRepository requests =
            mock(com.stockflow.order.internal.domain.PricingRequestRepository.class);
    private final QuotedShippingWarehouse quoted = new QuotedShippingWarehouse(quotes, warehouses, shippingWarehouses,
            orders, requests);

    private void quote(UUID origin, UUID owner, UUID drafter, UUID sender) {
        when(quotes.quoteOfOrder(ORDER)).thenReturn(Optional.of(new QuoteSearch.QuoteOfOrder(QUOTE, "QT-1", origin,
                owner, drafter, sender)));
    }

    @Test
    @DisplayName("chosen at the quote's warehouse, in the name of the customer's Sales owner when it was drawn up")
    void choosesTheQuotesWarehouseAsItsSalesOwner() {
        quote(HCM.id(), OWNER, DRAFTER, SENDER);
        when(warehouses.active()).thenReturn(List.of(HCM));
        when(shippingWarehouses.chooseFirst(ORDER, HCM.id(), OWNER)).thenReturn(Optional.of(
                new ShippingWarehouseService.Coverage(ORDER, HCM.id(), "HCM", "Kho Hồ Chí Minh", true, List.of(),
                        List.of())));

        assertThat(quoted.chooseForConfirmed(ORDER)).isTrue();
    }

    @Test
    @DisplayName("no Sales owner then: whoever drew it up; nobody recorded: whoever sent it")
    void theChooserFallsBackToTheDrafterThenTheSender() {
        when(warehouses.active()).thenReturn(List.of(HCM));
        when(shippingWarehouses.chooseFirst(any(), any(), any())).thenReturn(Optional.empty());

        quote(HCM.id(), null, DRAFTER, SENDER);
        quoted.chooseForConfirmed(ORDER);
        verify(shippingWarehouses).chooseFirst(ORDER, HCM.id(), DRAFTER);

        quote(HCM.id(), null, null, SENDER);
        quoted.chooseForConfirmed(ORDER);
        verify(shippingWarehouses).chooseFirst(ORDER, HCM.id(), SENDER);
    }

    @Test
    @DisplayName("the order already placed, or no longer CONFIRMED (chooseFirst empty): not chosen now")
    void alreadyPlacedIsNotChosen() {
        quote(HCM.id(), OWNER, DRAFTER, SENDER);
        when(warehouses.active()).thenReturn(List.of(HCM));
        when(shippingWarehouses.chooseFirst(ORDER, HCM.id(), OWNER)).thenReturn(Optional.empty());

        assertThat(quoted.chooseForConfirmed(ORDER)).isFalse();
    }

    @Test
    @DisplayName("fallbacks - no quote, a quote without a warehouse, its warehouse inactive, nobody to name: nothing is "
            + "chosen and Sales choose by hand")
    void fallbacksChooseNothing() {
        when(warehouses.active()).thenReturn(List.of(HCM));

        when(quotes.quoteOfOrder(ORDER)).thenReturn(Optional.empty());
        assertThat(quoted.chooseForConfirmed(ORDER)).as("no quote became the order").isFalse();

        quote(null, OWNER, DRAFTER, SENDER);
        assertThat(quoted.chooseForConfirmed(ORDER)).as("a quote sent before VC-9").isFalse();

        quote(UUID.randomUUID(), OWNER, DRAFTER, SENDER);
        assertThat(quoted.chooseForConfirmed(ORDER)).as("its warehouse no longer active").isFalse();

        quote(HCM.id(), null, null, null);
        assertThat(quoted.chooseForConfirmed(ORDER)).as("nobody to choose it in the name of").isFalse();

        verify(shippingWarehouses, never()).chooseFirst(any(), any(), any());
    }

    @Test
    @DisplayName("the quote's warehouse is named for the chooser's warning, active or not; none without a quote")
    void quotedWarehouseOf() {
        quote(HCM.id(), OWNER, DRAFTER, SENDER);
        when(warehouses.find(HCM.id())).thenReturn(Optional.of(HCM));
        assertThat(quoted.quotedWarehouseOf(ORDER)).contains(HCM);

        when(quotes.quoteOfOrder(ORDER)).thenReturn(Optional.empty());
        assertThat(quoted.quotedWarehouseOf(ORDER)).isEmpty();
    }
}
