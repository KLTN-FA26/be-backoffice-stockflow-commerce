package com.stockflow.order.internal.service;

import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.Order;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * L6 F2 (19/12/2026): an order confirmed while its route's warehouse was inactive gets no warehouse at its confirmation;
 * it must not wait for one nobody may choose. Exactly such an order - CONFIRMED, no warehouse - is open to the first
 * choice by hand and to a route change ({@link ShippingWarehouseService#awaitsFirstChoice}).
 */
class ShippingWarehouseFirstChoiceTest {

    private static Order order(OrderStatus status, UUID warehouse) {
        Order order = mock(Order.class);
        when(order.status()).thenReturn(status);
        when(order.shippingWarehouseId()).thenReturn(warehouse);
        return order;
    }

    @Test
    @DisplayName("a CONFIRMED order with no warehouse awaits its first choice; one with a warehouse, or not yet "
            + "confirmed, does not")
    void onlyAConfirmedOrderWithoutAWarehouse() {
        assertThat(ShippingWarehouseService.awaitsFirstChoice(order(OrderStatus.CONFIRMED, null))).isTrue();
        assertThat(ShippingWarehouseService.awaitsFirstChoice(order(OrderStatus.CONFIRMED, UUID.randomUUID())))
                .as("only a route change moves it").isFalse();
        assertThat(ShippingWarehouseService.awaitsFirstChoice(order(OrderStatus.DRAFT, null)))
                .as("chosen when it is confirmed").isFalse();
        assertThat(ShippingWarehouseService.awaitsFirstChoice(order(OrderStatus.PENDING_PAYMENT, null))).isFalse();
    }
}
