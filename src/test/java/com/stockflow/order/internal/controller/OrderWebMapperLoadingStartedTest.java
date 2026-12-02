package com.stockflow.order.internal.controller;

import com.stockflow.common.domain.Money;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** LC-HUY / LC-SAUXEP: {@code loadingStarted} tells the clients to hide Cancel and the address change. */
class OrderWebMapperLoadingStartedTest {

    private static OrderSummary order(OrderStatus status, Instant loadingStartedAt) {
        var lifecycle = new OrderSummary.Lifecycle(null, null, null, null, null, null, null, null, null, null, null,
                List.of(), List.of(), false, null, null, loadingStartedAt);
        return new OrderSummary(UUID.randomUUID(), "SO-1", UUID.randomUUID(), status, Money.vnd(1_000),
                List.of(), Instant.now(), null, null, null, null, null, null, null, null, null, null, null,
                lifecycle);
    }

    @Test
    @DisplayName("false by default: a summary without a lifecycle, and an order labelled or packed with no carton on a truck")
    void falseByDefault() {
        var bare = new OrderSummary(UUID.randomUUID(), "SO-2", UUID.randomUUID(), OrderStatus.CONFIRMED,
                Money.vnd(1_000), List.of(), Instant.now());
        assertThat(OrderWebMapper.loadingStarted(bare)).isFalse();
        assertThat(OrderWebMapper.toResponse(bare).loadingStarted()).isFalse();
        assertThat(OrderWebMapper.toResponse(order(OrderStatus.PICKING, null)).loadingStarted()).isFalse();
        assertThat(OrderWebMapper.toResponse(order(OrderStatus.PACKED, null)).loadingStarted()).isFalse();
    }

    @Test
    @DisplayName("true once the order's first carton was scanned onto a truck, and for an order past loading")
    void trueAfterTheFirstLoadedCarton() {
        assertThat(OrderWebMapper.toResponse(order(OrderStatus.PACKED, Instant.parse("2026-12-02T03:04:05Z")))
                .loadingStarted()).isTrue();
        assertThat(OrderWebMapper.loadingStarted(order(OrderStatus.SHIPPED, null))).isTrue();
        assertThat(OrderWebMapper.loadingStarted(order(OrderStatus.PARTIALLY_FULFILLED, null))).isTrue();
    }
}
