package com.stockflow.notification;

import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.OrderDelivered;
import com.stockflow.contracts.OrderReleased;
import com.stockflow.contracts.VehicleHandedOver;
import com.stockflow.notification.api.CustomerDirectory;
import com.stockflow.notification.api.SalesAudiences;
import com.stockflow.notification.api.SalesAudiences.SalesAudience;
import com.stockflow.notification.api.SalesOrderDirectory;
import com.stockflow.support.Await;
import com.stockflow.support.DemoData;
import com.stockflow.support.PostgresContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.test.ApplicationModuleTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * SOAT-CODE-4 #11: the three Sales notices of quote rework B4.3 through the path they really take - each event
 * published inside a transaction, the listener run after its commit, in a transaction and on a thread of its own
 * ({@code @ApplicationModuleListener}) - not by calling the bean. Only notification is booted, so no other module's
 * listener acts on these events; order's two ports are stood in for, as {@link NotificationModuleTest} does. A
 * transaction rolled back tells nobody.
 */
@ApplicationModuleTest(mode = ApplicationModuleTest.BootstrapMode.DIRECT_DEPENDENCIES)
@ActiveProfiles("test")
@Import(PostgresContainer.class)
class OrderFlowSalesNotificationListenerAfterCommitTest {

    private static final Duration ASYNC = Duration.ofSeconds(20);
    /** A real account to address: the inbox row's recipient is a foreign key to it. */
    private static final UUID SALES = DemoData.demoId("demo:wf02:user:demo.sales");

    @Autowired ApplicationEventPublisher publisher;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean CustomerDirectory customerDirectory;
    @MockitoBean com.stockflow.notification.api.ProductionOrderDirectory productionOrderDirectory;
    @MockitoBean SalesAudiences audiences;
    @MockitoBean SalesOrderDirectory orders;
    @MockitoBean com.stockflow.notification.api.EInvoiceDirectory einvoiceDirectory;

    private long told(String dedupeKey) {
        return jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE dedupe_key = ? "
                + "AND recipient_id = ? AND category = 'ORDER_PROGRESS'", Long.class, dedupeKey, SALES);
    }

    @Test
    @DisplayName("released, on the vehicle, delivered: each told after its commit; a rolled-back one never")
    void afterCommit() {
        UUID order = Identifiers.newId();
        UUID batch = Identifiers.newId();
        UUID load = Identifiers.newId();
        UUID shipment = Identifiers.newId();
        when(audiences.ofOrder(order)).thenReturn(Optional.of(new SalesAudience(List.of(SALES), false)));
        when(orders.orderNumber(order)).thenReturn(Optional.of("SO-AFTER-COMMIT"));

        UUID rolledBack = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            publisher.publishEvent(new OrderReleased(order, "DNI", Instant.now(), rolledBack));
            s.setRollbackOnly();
        });
        tx.executeWithoutResult(s -> {
            publisher.publishEvent(new OrderReleased(order, "DNI", Instant.now(), batch));
            publisher.publishEvent(new VehicleHandedOver(Identifiers.newId(), load, "SFC-DNI-261215-001-3",
                    UUID.randomUUID(), order, "SO-AFTER-COMMIT", UUID.randomUUID(), null, "51C-123.45", Instant.now(),
                    "Tài xế A"));
            publisher.publishEvent(new OrderDelivered(order, "SO-AFTER-COMMIT", UUID.randomUUID(), null,
                    BigDecimal.TEN, null, "VND", null, Instant.now(), shipment, null));
        });

        String released = "sales-order-released:" + order + ":" + batch;
        String vehicle = "sales-vehicle-handed-over:" + load + ":" + order;
        String delivered = "sales-order-delivered:" + order + ":" + shipment;
        Await.until("the three notices", ASYNC, () -> told(released) == 1 && told(vehicle) == 1
                && told(delivered) == 1);
        assertThat(told("sales-order-released:" + order + ":" + rolledBack)).as("rolled back: never published")
                .isZero();
        assertThat(jdbc.queryForObject("SELECT title FROM notification.user_notification WHERE dedupe_key = ?",
                String.class, delivered)).isEqualTo("Đơn SO-AFTER-COMMIT: một chuyến đã giao");
    }
}
