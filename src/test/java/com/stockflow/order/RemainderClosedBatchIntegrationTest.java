package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.ShipmentHandover;
import com.stockflow.order.internal.domain.WindowChangeReason;
import com.stockflow.order.internal.service.DeliveryBatchService;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.payment.api.BatchDeliveries;
import com.stockflow.support.ChatRows;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.ShipmentRows;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Run-through of wave 2, 4.5 and O1: a batch closed by a closure of the rest of the order, not by its cancellation. The
 * closure leaves the order DELIVERED here (PARTIALLY_FULFILLED while kept cartons wait), never CANCELLED, CLOSED or
 * COMPLETED, so the schedule read the closed batch "Chờ hàng" to staff and customer, the installment tied to it
 * {@code deliveryBatchClosed: false} ("chưa giao"), and its window could still be moved.
 *
 * <p>The goods: 4 cartons of 50 at 2,000, no VAT, two cartons a batch; 50% before batch 1 and 50% thirty days after
 * batch 2. Batch 1 is released, paid, handed over and delivered; the rest is closed before batch 2 is released.</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class RemainderClosedBatchIntegrationTest {

    @Autowired OrderService orders;
    @Autowired DeliveryBatchService batches;
    @Autowired BatchDeliveries batchDeliveries;
    @Autowired ApplicationContext context;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired com.stockflow.inventory.api.InventoryService inventory;

    private UUID orderId;

    @AfterEach
    void putTheStockBack() {
        if (orderId == null) {
            return;
        }
        WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, () -> jdbc.queryForList(
                "SELECT id FROM inventory.stock_reservation WHERE order_id = ? AND status = 'HELD'", UUID.class, orderId)
                .forEach(reservation -> inventory.release(reservation, "MANUAL_OVERRIDE")));
    }

    @Test
    @DisplayName("4.5, O1: batch 2 closed with the rest after batch 1 was delivered reads CLOSED to staff and customer, "
            + "is deliveryBatchClosed with no delivery for its installment, is left out of \"delivered, not "
            + "collected\", and its window no longer moves")
    void aBatchClosedWithTheRestReadsClosedEverywhere() {
        ConfirmedOrders confirmedOrders = new ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID staff = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID accountant = tx.execute(s -> ReferenceRows.user(entityManager));
        confirmedOrders.legalProfile(customer);
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by,
                                                     approved_at)
                VALUES (?, ?, 10000000000, 30, ?, NOW())""", Identifiers.newId(), customer, accountant));
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50, "STANDARD", true);
        CustomerSkuRows.stock(jdbc, tx, sku.sku(), 4 * 50);
        UUID draft = confirmedOrders.draft(customer, List.of(ConfirmedOrders.Line.cartons(sku, 4, 2_000)));
        orderId = confirmedOrders.sign(draft, List.of(
                new SalesContracts.Installment("Before batch 1", "BEFORE_DELIVERY", null, new BigDecimal("50"), null,
                        1),
                new SalesContracts.Installment("After batch 2", "AFTER_DELIVERY", null, new BigDecimal("50"), 30, 2)),
                2).orderId();
        confirmedOrders.awaitStatus(orderId, OrderStatus.CONFIRMED);
        List<UUID> batchIds = schedule().batches().stream().map(DeliveryBatchService.BatchView::batchId).toList();
        UUID first = batchIds.get(0);
        UUID second = batchIds.get(1);

        // Batch 1: released, its installment paid (the handover's gate), handed over and delivered.
        confirmedOrders.release(orderId, DemoData.WAREHOUSE_HCM, staff);
        UUID beforeBatch1 = jdbc.queryForObject("SELECT id FROM payment.installment WHERE order_id = ? AND seq = 1",
                UUID.class, orderId);
        confirmedOrders.pay(customer, beforeBatch1, new BigDecimal("200000"));
        orders.startPicking(orderId, staff);
        orders.markPacked(orderId, staff);
        OrderSummary order = orders.findById(orderId).orElseThrow();
        UUID shipment = ShipmentRows.ready(jdbc, tx, orderId, UUID.randomUUID());
        orders.recordHandover(orderId, new ShipmentHandover(shipment,
                List.of(new ShipmentHandover.Line(order.lines().getFirst().lineId(), 2 * 50)), Instant.now(), staff));
        orders.recordShipmentDelivered(orderId, shipment, staff);
        assertThat(state(schedule(), second)).as("before the closure: waiting to be released").isIn(
                DeliveryBatchService.BatchState.READY, DeliveryBatchService.BatchState.AWAITING_STOCK);
        assertThat(batchDeliveries.of(List.of(second))).as("neither delivered nor closed yet").isEmpty();

        orders.closeRemainder(orderId, CancellationReasonCode.CUSTOMER_REQUEST, "Khach khong lay dot 2", staff);
        assertThat(orders.findById(orderId).orElseThrow().status()).as("not a closed order")
                .isNotIn(OrderStatus.CANCELLED, OrderStatus.CLOSED, OrderStatus.COMPLETED);

        assertThat(state(schedule(), first)).isEqualTo(DeliveryBatchService.BatchState.DELIVERED);
        assertThat(state(schedule(), second)).as("staff").isEqualTo(DeliveryBatchService.BatchState.CLOSED);
        assertThat(state(WithCurrentUser.call(TestUsers.admin(), DataScope.ALL,
                () -> batches.scheduleOfCustomer(customer, orderId)), second)).as("customer")
                .isEqualTo(DeliveryBatchService.BatchState.CLOSED);
        var read = batchDeliveries.of(batchIds);
        assertThat(read.get(second)).as("what the installment's deliveryBatchClosed reads").satisfies(b -> {
            assertThat(b.closed()).isTrue();
            assertThat(b.deliveredAt()).isNull();
        });
        assertThat(read.get(first).deliveredAt()).isNotNull();
        assertThat(read.get(first).closed()).isFalse();
        assertThat(batchDeliveries.closedUndelivered(batchIds)).as("the owing filter's exclusion")
                .containsExactly(second);

        CurrentUser sales = confirmedOrders.sales();
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);
        Throwable moved = catchThrowable(() -> WithCurrentUser.call(sales, DataScope.ALL, () -> batches.changeWindow(
                sales, orderId, second, new DeliveryBatchService.WindowChange(today.plusDays(30), today.plusDays(32),
                        WindowChangeReason.CUSTOMER_REQUEST, "Khach xin doi lich", null, consent))));
        assertThat(moved).as("O1: a closed batch's window no longer moves").isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) moved).errorCode()).isEqualTo(ErrorCode.CONFLICT);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.delivery_batch_window_change "
                + "WHERE delivery_batch_id = ?", Long.class, second)).isZero();
    }

    private DeliveryBatchService.Schedule schedule() {
        return WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, () -> batches.schedule(orderId));
    }

    private static DeliveryBatchService.BatchState state(DeliveryBatchService.Schedule schedule, UUID batchId) {
        return schedule.batches().stream().filter(b -> b.batchId().equals(batchId)).findFirst().orElseThrow()
                .state();
    }
}
