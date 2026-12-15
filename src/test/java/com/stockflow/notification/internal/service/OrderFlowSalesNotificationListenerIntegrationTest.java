package com.stockflow.notification.internal.service;

import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.OrderDelivered;
import com.stockflow.contracts.OrderReleased;
import com.stockflow.contracts.VehicleHandedOver;
import com.stockflow.notification.api.SalesAudiences;
import com.stockflow.notification.api.SalesOrderDirectory;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Quote rework B4.3 against the real inbox, the real audience rule and order's real number lookup, on the WF-05 demo
 * order WF5-B: each of the three notices reaches exactly the Sales who look after the order's customer, and the same
 * event delivered again (the publication registry retries a listener) tells nobody twice.
 */
@IntegrationTest
@Import(PostgresContainer.class)
class OrderFlowSalesNotificationListenerIntegrationTest {

    private static final UUID WF5_B = DemoData.demoId("demo:wf05:order:WF5-B");
    private static final UUID MOC = DemoData.demoId("demo:wf05:customer:MOC");

    @Autowired OrderFlowSalesNotificationListener proxied;
    @Autowired SalesAudiences audiences;
    @Autowired SalesOrderDirectory orders;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    /**
     * The listener's own instance: through its proxy {@code @ApplicationModuleListener} would run it on another
     * thread. Calling it, rather than publishing the events, keeps every other module's listener away from the demo
     * order (a fake {@code VehicleHandedOver} would record goods leaving).
     */
    private OrderFlowSalesNotificationListener listener() {
        return AopTestUtils.getUltimateTargetObject(proxied);
    }

    private List<UUID> told(String dedupeKey) {
        return jdbc.queryForList("SELECT recipient_id FROM notification.user_notification WHERE dedupe_key = ? "
                + "AND category = 'ORDER_PROGRESS' ORDER BY recipient_id", UUID.class, dedupeKey);
    }

    private List<UUID> expectedAudience() {
        List<UUID> expected = tx.execute(s -> audiences.ofOrder(WF5_B).orElseThrow().userIds()).stream().sorted()
                .toList();
        assertThat(expected).as("the order's customer has someone on Sales' side").isNotEmpty();
        return expected;
    }

    @Test
    @DisplayName("order reads its own number for the notice")
    void theOrderNumberComesFromOrder() {
        String number = jdbc.queryForObject("SELECT order_number FROM ordering.customer_order WHERE id = ?",
                String.class, WF5_B);
        Optional<String> known = tx.execute(s -> orders.orderNumber(WF5_B));
        Optional<String> unknown = tx.execute(s -> orders.orderNumber(UUID.randomUUID()));
        assertThat(known).contains(number);
        assertThat(unknown).isEmpty();
    }

    @Test
    @DisplayName("released: the order's Sales told once, a replayed event adds nothing")
    void released() {
        UUID batch = jdbc.queryForObject("""
                SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? AND c.status <> 'CANCELLED' AND b.seq = 2""", UUID.class, WF5_B);
        OrderReleased event = new OrderReleased(WF5_B, "DNI", Instant.now(), batch);
        tx.executeWithoutResult(s -> listener().on(event));
        tx.executeWithoutResult(s -> listener().on(event));

        String key = "sales-order-released:" + WF5_B + ":" + batch;
        assertThat(told(key)).containsExactlyElementsOf(expectedAudience());
        String number = jdbc.queryForObject("SELECT order_number FROM ordering.customer_order WHERE id = ?",
                String.class, WF5_B);
        assertThat(jdbc.queryForList("SELECT title FROM notification.user_notification WHERE dedupe_key = ?",
                String.class, key)).allSatisfy(title -> assertThat(title).isEqualTo("Đơn " + number + " đã xuất kho"));
    }

    @Test
    @DisplayName("on the vehicle: the order's Sales told once per vehicle")
    void vehicle() {
        UUID load = Identifiers.newId();
        VehicleHandedOver event = new VehicleHandedOver(Identifiers.newId(), load, "SFC-DNI-261215-001-3",
                UUID.randomUUID(), WF5_B, "SO-WF5-B", MOC, null, "51C-123.45", Instant.now(), "Tài xế A");
        tx.executeWithoutResult(s -> listener().on(event));
        tx.executeWithoutResult(s -> listener().on(event));

        assertThat(told("sales-vehicle-handed-over:" + load + ":" + WF5_B)).containsExactlyElementsOf(
                expectedAudience());
    }

    @Test
    @DisplayName("delivered: the order's Sales told once per shipment")
    void delivered() {
        UUID shipment = Identifiers.newId();
        OrderDelivered event = new OrderDelivered(WF5_B, "SO-WF5-B", MOC, null, BigDecimal.TEN, null, "VND", null,
                Instant.now(), shipment, null);
        tx.executeWithoutResult(s -> listener().on(event));
        tx.executeWithoutResult(s -> listener().on(event));

        assertThat(told("sales-order-delivered:" + WF5_B + ":" + shipment)).containsExactlyElementsOf(
                expectedAudience());
    }
}
