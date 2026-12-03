package com.stockflow.order.internal.controller;

import com.stockflow.common.domain.Money;
import com.stockflow.design.api.SkuDesign;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.controller.dto.OrderResponse;
import com.stockflow.order.internal.controller.dto.QuoteRequests;
import com.stockflow.order.internal.service.OrderReleases;
import com.stockflow.order.internal.service.OrderSources;
import com.stockflow.order.internal.service.Quotes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Flow audit 2026-12-03, what the order and quote views answer: the design a line of a customer's own SKU is printed to
 * (L5 / L9 - an order converted from a quote is recognised as print lines again), the price of a carton (F3), the
 * shipping warehouse Sales chose (L1) and whether the warehouse may release now (L2 / L7).
 */
class OrderWebMapperFlowAuditTest {

    private static final String OWN_SKU = "LY12OZ-0312345678-01";
    private static final UUID SNAPSHOT = UUID.randomUUID();
    private static final UUID LEGACY_SNAPSHOT = UUID.randomUUID();

    private static OrderSummary converted() {
        return new OrderSummary(UUID.randomUUID(), "SO-1", UUID.randomUUID(), OrderStatus.CONFIRMED,
                Money.vnd(2_500_000), List.of(
                new OrderSummary.LineSummary(UUID.randomUUID(), OWN_SKU, 1000, Money.vnd(2_500), Money.vnd(2_500_000),
                        List.of(), null, null, null, 1, 1000),
                new OrderSummary.LineSummary(UUID.randomUUID(), "CUP-BLANK", 10, Money.vnd(100), Money.vnd(1_000),
                        List.of(), LEGACY_SNAPSHOT, null, null)),
                Instant.now());
    }

    private static OrderSources.Extras extras() {
        return new OrderSources.Extras(UUID.randomUUID(), "QT-1", Map.of(OWN_SKU,
                new SkuDesign(OWN_SKU, UUID.randomUUID(), "Logo trà sữa", null, SNAPSHOT)));
    }

    @Test
    @DisplayName("L5 / L9: a line converted from a quote names its SKU's approved snapshot - a print line again; a "
            + "legacy print line keeps its own")
    void convertedLinesKeepTheirDesign() {
        OrderResponse response = OrderWebMapper.toResponse(converted(), true, null, extras());

        assertThat(response.lines()).extracting(OrderResponse.Line::designSnapshotId)
                .containsExactly(SNAPSHOT, LEGACY_SNAPSHOT);
        assertThat(response.lines().getFirst().designName()).isEqualTo("Logo trà sữa");
    }

    @Test
    @DisplayName("without the SKU's design read (a list), the line stays as stored")
    void withoutExtrasAsStored() {
        assertThat(OrderWebMapper.toResponse(converted()).lines()).extracting(OrderResponse.Line::designSnapshotId)
                .containsExactly(null, LEGACY_SNAPSHOT);
    }

    @Test
    @DisplayName("F3: a carton line answers the price of a carton (price of a piece x pieces); a line not in cartons "
            + "and a reader without prices, none")
    void cartonPrice() {
        OrderResponse response = OrderWebMapper.toResponse(converted(), true, null, extras());

        assertThat(response.lines().getFirst().cartonPrice()).isEqualByComparingTo("2500000");
        assertThat(response.lines().get(1).cartonPrice()).isNull();
        assertThat(response.withoutMoney().lines()).extracting(OrderResponse.Line::cartonPrice).containsOnlyNulls();
    }

    @Test
    @DisplayName("L1 / L2: the shipping warehouse chosen and the release readiness are carried through every with-")
    void shippingWarehouseAndReadiness() {
        UUID warehouse = UUID.randomUUID();
        UUID batch = UUID.randomUUID();
        OrderResponse response = OrderWebMapper.toResponse(converted())
                .withShippingWarehouse(warehouse, "HCM", "Kho HCM")
                .withReleaseReadiness(OrderWebMapper.toReadiness(new OrderReleases.ReleaseReadiness(false,
                        "ORDER_STOCK_NOT_HELD", "BATCH", batch, 1, 20, 0, warehouse)))
                .withVersion(3L).withoutMoney();

        assertThat(response.shippingWarehouseId()).isEqualTo(warehouse);
        assertThat(response.shippingWarehouseCode()).isEqualTo("HCM");
        assertThat(response.shippingWarehouseName()).isEqualTo("Kho HCM");
        assertThat(response.warehouseId()).as("the release warehouse is another field").isNull();
        assertThat(response.releaseReadiness()).isEqualTo(new OrderResponse.ReleaseReadiness(false,
                "ORDER_STOCK_NOT_HELD", "BATCH", batch, 1, 20, 0));
        assertThat(OrderWebMapper.toResponse(converted()).releaseReadiness()).isNull();
    }

    @Test
    @DisplayName("F3: the quote request's carton price reaches the service; a quote line answers its carton prices")
    void quoteCartonPrice() {
        QuoteRequests.Line sent = new QuoteRequests.Line(OWN_SKU, 20, null, null, null, new BigDecimal("2500000"));
        QuoteRequests.Line old = new QuoteRequests.Line(OWN_SKU, 20, List.of(new QuoteRequests.Tier(1,
                new BigDecimal("2400"))));

        assertThat(QuoteWebMapper.lines(List.of(sent, old))).extracting(Quotes.Line::cartonPrice)
                .containsExactly(new BigDecimal("2500000"), null);
        assertThat(QuoteWebMapper.perCarton(new BigDecimal("2500"), 1000)).isEqualByComparingTo("2500000");
        assertThat(QuoteWebMapper.perCarton(null, 1000)).isNull();
        assertThat(QuoteWebMapper.perCarton(new BigDecimal("2500"), null)).isNull();
    }
}
