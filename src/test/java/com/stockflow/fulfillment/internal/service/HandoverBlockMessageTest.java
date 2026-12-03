package com.stockflow.fulfillment.internal.service;

import com.stockflow.order.api.HandoverBlock;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class HandoverBlockMessageTest {

    @Test
    void unpaidInstallmentShowsTheAmount() {
        HandoverBlock b = new HandoverBlock(UUID.randomUUID(), "SO-1", "ORDER_BALANCE_NOT_PAID",
                List.of("ORDER_BALANCE_NOT_PAID"), new BigDecimal("1500000.00"), "VND", 1, null);
        assertThat(DispatchService.describeBlock(b)).isEqualTo("SO-1 (ORDER_BALANCE_NOT_PAID, 1500000 VND due)");
    }

    @Test
    void holdShowsTheReasonAndNoAmount() {
        HandoverBlock b = new HandoverBlock(UUID.randomUUID(), "SO-2", "ORDER_INVALID_TRANSITION",
                List.of("ORDER_INVALID_TRANSITION"), BigDecimal.ZERO, "VND", null, null, "ADDRESS");
        assertThat(DispatchService.describeBlock(b)).isEqualTo("SO-2 (Đơn đang bị treo: địa chỉ giao)")
                .doesNotContain("VND");
    }
}
