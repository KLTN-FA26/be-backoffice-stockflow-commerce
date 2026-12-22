package com.stockflow.order.internal.controller;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderNumber;
import com.stockflow.order.internal.domain.ReturnChannel;
import com.stockflow.order.internal.domain.ReturnPolicy;
import com.stockflow.order.internal.domain.ReturnReason;
import com.stockflow.order.internal.domain.ReturnRequest;
import com.stockflow.order.internal.domain.ReturnResolution;
import com.stockflow.order.internal.service.ReturnRequestQueries;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The warehouse a return's goods come back to, on the back office's row and detail: the return receipt screen fills
 * it in from there (its order's, where {@code ReturnReceiptService} opens the receipt) instead of asking for it. The
 * customer's own list carries none.
 */
class ReturnWarehouseResponseTest {

    private static final Instant DELIVERED = Instant.parse("2026-10-20T03:00:00Z");
    private static final Instant NOW = DELIVERED.plus(Duration.ofDays(2));
    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final UUID LINE = UUID.randomUUID();
    private static final UUID WAREHOUSE = UUID.randomUUID();

    private static ReturnRequest requested() {
        Order order = new Order(new OrderId(UUID.randomUUID()), OrderNumber.of(LocalDate.of(2026, 10, 15), 1), CUSTOMER,
                UUID.randomUUID(), List.of(new OrderLine(LINE, new Sku("CUP-12OZ"), 100, Money.vnd(2_000), null,
                List.of())), OrderStatus.DELIVERED, DELIVERED.minus(Duration.ofDays(10)), null, 3L);
        order.restoreLifecycle(null, null, null, DELIVERED.minus(Duration.ofDays(1)), DELIVERED, null, null, null, null);
        return ReturnRequest.open("RMA-20261217-0001", UUID.randomUUID(), order, ReturnChannel.PORTAL,
                ReturnReason.PRINT_DEFECT, null, ReturnResolution.REFUND, List.of(new ReturnRequest.Claim(LINE, 10)),
                Map.of(), Set.of(), CUSTOMER, NOW, ReturnPolicy.defaults());
    }

    private static ReturnRequestQueries.Item item(ReturnRequest r) {
        return new ReturnRequestQueries.Item(r.id(), r.rmaNumber(), r.orderId(), r.orderNumber(), r.customerId(),
                r.status(), r.reason(), r.requestedResolution(), r.channel().name(), r.requestedAt(),
                r.returnDeadline(), r.settlementAmount(), BigDecimal.ZERO, BigDecimal.ZERO, r.currency(),
                r.vatAdjustmentRequired(), r.closedAt(), r.version(), r.shipmentId(), r.refusalReason(),
                false, false, r.decidedAt());
    }

    @Test
    @DisplayName("the back-office row and detail name the warehouse the goods come back to")
    void staffSeeTheWarehouse() {
        ReturnRequest request = requested();

        assertThat(ReturnWebMapper.toRow(item(request), null, WAREHOUSE).warehouseId()).isEqualTo(WAREHOUSE);
        assertThat(ReturnWebMapper.toResponse(request, List.of(), key -> null, null, ReturnWebMapper.Names.NONE,
                WAREHOUSE).warehouseId()).isEqualTo(WAREHOUSE);
    }

    @Test
    @DisplayName("an order that never left a warehouse, and the customer's own list, name none")
    void noneOtherwise() {
        ReturnRequest request = requested();

        assertThat(ReturnWebMapper.toRow(item(request)).warehouseId()).isNull();
        assertThat(ReturnWebMapper.toResponse(request, List.of()).warehouseId()).isNull();
        assertThat(ReturnWebMapper.toCustomerRow(item(request)).warehouseId()).isNull();
    }
}
