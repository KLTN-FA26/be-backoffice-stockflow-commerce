package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.ShortfallCard;
import com.stockflow.order.internal.domain.ShortfallCards;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P7c (owner 12/12/2026; 17 §4.13 step 54a): the production order a make-up delivery carried out gets for what its
 * warehouse cannot hold. The draw-up runs after the execution's commit, beside the warehouse's next step on the order
 * (the release, the pick task): it reads the card again under the order's lock and writes the order only when it held
 * more - a save moves the order's version, and a needless one answered that step OPTIMISTIC_LOCK
 * (ShortfallCardIntegrationTest aMakeUpRidesWithTheNextBatch).
 */
class ProductionOrderMakeUpDrawUpTest {

    private static final Instant AT = Instant.parse("2026-12-14T03:00:00Z");
    private static final UUID USER = UUID.randomUUID();
    private static final UUID ORDER = UUID.randomUUID();

    private final OrderRepository orders = mock(OrderRepository.class);
    private final ProductionOrderRepository productionOrders = mock(ProductionOrderRepository.class);
    private final ShippingWarehouseService shippingWarehouses = mock(ShippingWarehouseService.class);
    private final ShortfallCards cards = mock(ShortfallCards.class);
    private final Order order = mock(Order.class);
    private ProductionOrderService service;

    @BeforeEach
    void setUp() {
        service = new ProductionOrderService(productionOrders, null, null, orders, null, shippingWarehouses,
                null, null, null, null, Clock.fixed(AT, ZoneOffset.UTC), null, null, null, null, null, null, null, null,
                null, null, null);
        service.makeUps(cards);
        when(orders.findByIdForUpdate(new OrderId(ORDER))).thenReturn(Optional.of(order));
        when(order.id()).thenReturn(new OrderId(ORDER));
        when(productionOrders.ofSalesOrder(ORDER)).thenReturn(List.of());
    }

    private static ShortfallCard executed() {
        ShortfallCard card = ShortfallCard.drawUp(UUID.randomUUID(), "SO-1-GT1", ORDER, UUID.randomUUID(),
                UUID.randomUUID(), LocalDate.of(2026, 12, 14), 2, List.of(new ShortfallCard.Line(UUID.randomUUID(),
                        "SKU-1", 2, 1, 1, List.of("WRONG_ITEM"))), 0, 7, AT);
        card.chooseForSales(ShortfallCard.Choice.MAKE_UP_SEPARATE, USER, null, "{}", AT);
        card.executeMakeUp(UUID.randomUUID(), null, USER, false, AT);
        return card;
    }

    @Test
    @DisplayName("held in full at the execution: nothing drawn up and the order not written")
    void heldInFullWritesNothing() {
        ShortfallCard card = executed();
        when(cards.find(card.id())).thenReturn(Optional.of(card));
        when(shippingWarehouses.holdMakeUps(order)).thenReturn(false);
        when(shippingWarehouses.makeUpShortCartons(order, card)).thenReturn(Map.of());

        assertThat(service.drawUpMakeUp(card.id())).isEmpty();
        verify(orders, never()).save(any());
        verify(productionOrders, never()).save(any());
    }

    @Test
    @DisplayName("released while it waited for the order's lock: read again under it, nothing held, nothing written")
    void releasedMeanwhile() {
        ShortfallCard awaiting = executed();
        ShortfallCard released = executed();
        released.releaseMakeUp(USER, AT.plusSeconds(60));
        when(cards.find(awaiting.id())).thenReturn(Optional.of(awaiting), Optional.of(released));

        assertThat(service.drawUpMakeUp(awaiting.id())).isEmpty();
        verify(orders).findByIdForUpdate(new OrderId(ORDER));
        verify(shippingWarehouses, never()).holdMakeUps(any(Order.class));
        verify(orders, never()).save(any());
    }

    @Test
    @DisplayName("more held now than at the execution, and nothing short: the order is saved with its new holds")
    void heldMoreIsSaved() {
        ShortfallCard card = executed();
        when(cards.find(card.id())).thenReturn(Optional.of(card));
        when(shippingWarehouses.holdMakeUps(order)).thenReturn(true);
        when(shippingWarehouses.makeUpShortCartons(order, card)).thenReturn(Map.of());

        assertThat(service.drawUpMakeUp(card.id())).isEmpty();
        verify(orders).save(order);
    }
}
