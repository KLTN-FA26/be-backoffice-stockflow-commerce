package com.stockflow.order;

import com.stockflow.common.security.DataScope;
import com.stockflow.order.api.CancellationOutcome;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.api.HoldReason;
import com.stockflow.order.api.ListOrdersQuery;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.ShipmentHandover;
import com.stockflow.order.internal.service.OrderReleases;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.ShipmentRows;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import com.stockflow.support.DemoData;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SORT-COL-0303 for the back-office order list: the order the coordinator just dealt with comes first. The list is
 * ordered by {@code coalesce(last_modified_at, created_at)}, and the order row records a change only when one of its own
 * columns moves - so every kind of news about an order has to reach that stamp, or he has to search for the order
 * instead of finding it on top.
 *
 * <p>Each test makes an older order and a newer one, checks that the newer one is first, then does one thing to the older
 * one and checks that it took the top: a status transition, a hold, a payment that confirms nothing, a shipment handed
 * over, a cancellation request. What is shown first is read from the list itself, not from the stamp.</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = "stockflow.upload-inspection.enabled=false")
class OrderListBumpIntegrationTest {

    private static final long PRICE = 1_000_000;

    @Autowired OrderService orders;
    @Autowired OrderReleases releases;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @Autowired com.stockflow.inventory.api.InventoryService inventory;
    @Autowired org.springframework.context.ApplicationEventPublisher publisher;

    private ConfirmedOrders confirmedOrders;
    private UUID customer;
    private UUID staff;
    private String sku;
    private final List<UUID> placed = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void customerWithItsOwnSku() {
        confirmedOrders = new ConfirmedOrders(context);
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        staff = tx.execute(s -> ReferenceRows.user(entityManager));
        sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50).sku();
    }

    @AfterEach
    void putTheStockBack() {
        WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, () -> placed.forEach(id -> {
            OrderStatus status = orders.findById(id).orElseThrow().status();
            Long packed = jdbc.queryForObject("SELECT count(*) FROM ordering.customer_order WHERE id = ? AND packed_at "
                    + "IS NOT NULL", Long.class, id);
            if (status.canTransitionTo(OrderStatus.CANCELLED) && packed == 0) {
                orders.cancel(id, "TEST_CLEANUP");
            } else {
                jdbc.queryForList("SELECT id FROM inventory.stock_reservation WHERE order_id = ? AND status = 'HELD'",
                        UUID.class, id).forEach(reservation -> inventory.release(reservation, "MANUAL_OVERRIDE"));
            }
        }));
    }

    // ---------------------------------------------------------------------------------------------------- helpers

    private ConfirmedOrders.Signed signed() {
        var signed = confirmedOrders.signed(customer, ConfirmedOrders.Line.units(sku, 4, PRICE));
        placed.add(signed.orderId());
        return signed;
    }

    /** Signed with two installments: 30% on signing, the rest before delivery. */
    private ConfirmedOrders.Signed signedInTwoInstallments() {
        var signed = confirmedOrders.signed(customer, List.of(
                new SalesContracts.Installment("Deposit", "ON_SIGNING", null, new BigDecimal("30"), 3, null),
                new SalesContracts.Installment("Rest", "BEFORE_DELIVERY", null, new BigDecimal("70"), null, null)),
                ConfirmedOrders.Line.units(sku, 4, PRICE));
        placed.add(signed.orderId());
        return signed;
    }

    /** Confirmed, released from HCM and picking. */
    private OrderSummary picking() {
        CustomerSkuRows.stock(jdbc, tx, sku, 4);
        UUID orderId = confirmedOrders.confirmed(customer, ConfirmedOrders.Line.units(sku, 4, PRICE)).orderId();
        placed.add(orderId);
        confirmedOrders.release(orderId, DemoData.WAREHOUSE_HCM, staff);
        return orders.startPicking(orderId, staff);
    }

    /** What the back-office list, with no sort asked for, shows first among {@code ids}. */
    private UUID topOf(UUID... ids) {
        List<UUID> wanted = List.of(ids);
        List<UUID> shown = new ArrayList<>();
        for (int page = 0; shown.size() < wanted.size(); page++) {
            var items = orders.list(new ListOrdersQuery(page, 200, null, List.of(), customer, null, null, null)).items();
            assertThat(items).as("every order asked about is on the list").isNotEmpty();
            items.stream().map(OrderSummary::orderId).filter(wanted::contains).forEach(shown::add);
        }
        return shown.getFirst();
    }

    /** Waits for a moment on the clock, so that the stamp of what follows is later than every stamp before it. */
    private static void later() {
        Instant start = Instant.now();
        while (!Instant.now().isAfter(start.plusMillis(5))) {
            Thread.onSpinWait();
        }
    }

    // ------------------------------------------------------------------------------------------------------ tests

    @Test
    @DisplayName("a status transition (the installment on signing is paid, the order is confirmed) brings the order to the top")
    void statusTransition() {
        var older = signed();
        later();
        var newer = signed();
        assertThat(topOf(older.orderId(), newer.orderId())).as("a new order is on top").isEqualTo(newer.orderId());

        later();
        confirmedOrders.pay(older);
        assertThat(orders.findById(older.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(topOf(older.orderId(), newer.orderId())).isEqualTo(older.orderId());
    }

    @Test
    @DisplayName("putting an order on hold, and resolving the hold, each bring it to the top")
    void holdAndResolve() {
        OrderSummary older = picking();
        later();
        OrderSummary newer = picking();
        assertThat(topOf(older.orderId(), newer.orderId())).isEqualTo(newer.orderId());

        later();
        assertThat(orders.putOnHold(older.orderId(), HoldReason.ADDRESS, "sai phường", staff).status())
                .isEqualTo(OrderStatus.ON_HOLD);
        assertThat(topOf(older.orderId(), newer.orderId())).as("held").isEqualTo(older.orderId());

        later();
        orders.putOnHold(newer.orderId(), HoldReason.ADDRESS, "sai phường", staff);
        assertThat(topOf(older.orderId(), newer.orderId())).as("the other one held later").isEqualTo(newer.orderId());
        later();
        orders.resolveHold(older.orderId(), "khách đã xác nhận", staff);
        assertThat(topOf(older.orderId(), newer.orderId())).as("hold resolved").isEqualTo(older.orderId());
    }

    @Test
    @DisplayName("a payment that confirms nothing (the second installment of a confirmed order) brings the order to the top")
    void paymentRecorded() {
        var older = signedInTwoInstallments();
        confirmedOrders.pay(older);
        later();
        var newer = signed();
        assertThat(topOf(older.orderId(), newer.orderId())).isEqualTo(newer.orderId());

        later();
        BigDecimal rest = jdbc.queryForObject("SELECT amount FROM payment.installment WHERE id = ?", BigDecimal.class,
                older.seq(2));
        confirmedOrders.pay(customer, older.seq(2), rest);
        assertThat(orders.findById(older.orderId()).orElseThrow().status()).as("nothing else moved")
                .isEqualTo(OrderStatus.CONFIRMED);
        assertThat(topOf(older.orderId(), newer.orderId())).isEqualTo(older.orderId());
    }

    @Test
    @DisplayName("a shipment handed over to the carrier brings the order to the top")
    void shipmentHandedOver() {
        OrderSummary older = picking();
        orders.markPacked(older.orderId(), staff);
        later();
        OrderSummary newer = picking();
        assertThat(topOf(older.orderId(), newer.orderId())).isEqualTo(newer.orderId());

        later();
        UUID shipment = ShipmentRows.ready(jdbc, tx, older.orderId(), UUID.randomUUID());
        orders.recordHandover(older.orderId(), new ShipmentHandover(shipment,
                List.of(new ShipmentHandover.Line(older.lines().getFirst().lineId(), 4)), Instant.now(), staff));
        assertThat(topOf(older.orderId(), newer.orderId())).isEqualTo(older.orderId());

        later();
        orders.putOnHold(newer.orderId(), HoldReason.ADDRESS, null, staff);
        later();
        orders.recordShipmentDelivered(older.orderId(), shipment, staff);
        assertThat(topOf(older.orderId(), newer.orderId())).as("the shipment arrived").isEqualTo(older.orderId());
    }

    @Test
    @DisplayName("a cancellation request from the customer brings the order to the top")
    void cancellationRequested() {
        OrderSummary older = picking();
        later();
        OrderSummary newer = picking();
        assertThat(topOf(older.orderId(), newer.orderId())).isEqualTo(newer.orderId());

        later();
        var asked = orders.cancelOwn(older.orderId(), customer, CancellationReasonCode.CUSTOMER_REQUEST, "đổi ý", staff);
        assertThat(asked.result()).isEqualTo(CancellationOutcome.Result.REQUESTED);
        assertThat(topOf(older.orderId(), newer.orderId())).isEqualTo(older.orderId());
    }

    @Test
    @DisplayName("SORT-HD-0303: an event of the order's contract - customer signed, change asked, terms review asked or "
            + "decided, status changed - brings the order to the top")
    void contractEvents() {
        var older = signed();
        later();
        var newer = signed();
        UUID olderContract = jdbc.queryForObject("SELECT id FROM ordering.sales_contract WHERE order_id = ?", UUID.class,
                older.orderId());
        UUID newerContract = jdbc.queryForObject("SELECT id FROM ordering.sales_contract WHERE order_id = ?", UUID.class,
                newer.orderId());
        Instant now = Instant.now();
        List<java.util.function.BiFunction<ConfirmedOrders.Signed, UUID, Object>> events = List.of(
                (o, contract) -> new com.stockflow.contracts.ContractCustomerSigned(o.orderId(), contract, 1,
                        o.contractNumber(), o.orderNumber(), customer, now),
                (o, contract) -> new com.stockflow.contracts.ContractChangeRequested(o.orderId(), contract, 1,
                        o.contractNumber(), o.orderNumber(), customer, now),
                (o, contract) -> new com.stockflow.contracts.ContractTermsReviewRequested(o.orderId(), contract, 1,
                        o.contractNumber(), o.orderNumber(), staff, now),
                (o, contract) -> new com.stockflow.contracts.ContractTermsReviewDecided(o.orderId(), contract, 1,
                        o.contractNumber(), o.orderNumber(), customer, "APPROVED", staff, staff, now),
                (o, contract) -> new com.stockflow.contracts.SalesContractStatusChanged(contract, o.contractNumber(),
                        o.orderId(), o.orderNumber(), customer, "SIGNED", staff, now));
        for (var event : events) {
            later();
            tx.executeWithoutResult(status -> publisher.publishEvent(event.apply(newer, newerContract)));
            assertThat(topOf(older.orderId(), newer.orderId())).as("the newer order is touched last: "
                    + event.apply(newer, newerContract).getClass().getSimpleName()).isEqualTo(newer.orderId());
            later();
            tx.executeWithoutResult(status -> publisher.publishEvent(event.apply(older, olderContract)));
            assertThat(topOf(older.orderId(), newer.orderId())).as(event.apply(older, olderContract).getClass()
                    .getSimpleName()).isEqualTo(older.orderId());
        }
    }
}
