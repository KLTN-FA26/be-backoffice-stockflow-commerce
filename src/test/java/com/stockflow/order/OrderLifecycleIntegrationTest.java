package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.DataScope;
import com.stockflow.order.api.CancellationOutcome;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.HoldReason;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderStatusChange;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.ShipmentHandover;
import com.stockflow.order.internal.service.CancellationRequestService;
import com.stockflow.order.internal.service.CustomerOrders;
import com.stockflow.order.internal.service.OrderReleases;
import com.stockflow.order.internal.service.OrderSettlementService;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * G3-2 (SCRUM-239/246/247) against a real database: the whole lifecycle through {@code OrderService} - the in-process
 * API fulfillment calls (A1) - with the transition trigger, the history rows, closing the remainder of a split order,
 * cancellation requests after a partial shipment, the customer's view of a request, and concurrent transitions under
 * the row lock. Every order is a contract's, confirmed by its installment on signing ({@link ConfirmedOrders}); what
 * the money does after a delivery is the payment module's tests (4B-10 removed the ledger and the billing that went
 * with it).
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = "stockflow.upload-inspection.enabled=false")
class OrderLifecycleIntegrationTest {

    private static final long PRICE = 1_000_000;

    @Autowired OrderService orders;
    @Autowired OrderReleases releases;
    @Autowired com.stockflow.customer.api.CustomerService customers;
    @Autowired CancellationRequestService cancellationRequests;
    @Autowired CustomerOrders customerOrders;
    @Autowired OrderSettlementService settlements;
    @Autowired com.stockflow.invoicing.internal.service.EInvoiceIssuance einvoices;
    @Autowired com.stockflow.inventory.api.InventoryService inventory;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;

    private UUID customer;
    private String sku;
    private ConfirmedOrders confirmedOrders;
    private UUID staff;
    private final List<UUID> placed = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void customerWithItsOwnSku() {
        confirmedOrders = new ConfirmedOrders(context);
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        staff = tx.execute(s -> ReferenceRows.user(entityManager));
        // A contract's lines are only ever the customer's own SKUs, in cartons (14 BR-04, BR-08).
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

    /** A CONFIRMED order of {@code units} pieces, at least two: one carton of them (14 BR-08), its stock in HCM. */
    private OrderSummary place(int units) {
        CustomerSkuRows.stock(jdbc, tx, sku, units);
        UUID orderId = confirmedOrders.confirmed(customer,
                ConfirmedOrders.Line.units(sku, units, PRICE)).orderId();
        // Split shipments throughout: Sales allowed them on the order (PACK-PARTIAL, lead's decision 2026-10-21).
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.customer_order SET allow_partial_shipment = TRUE WHERE id = ?", orderId));
        placed.add(orderId);
        return orders.findById(orderId).orElseThrow();
    }

    private OrderStatus statusOf(UUID orderId) {
        return orders.findById(orderId).orElseThrow().status();
    }

    private OrderStatus statusOf(OrderSummary order) {
        return orders.findById(order.orderId()).orElseThrow().status();
    }

    /** Confirmed, released and picking. */
    private OrderSummary picking(int units) {
        OrderSummary order = place(units);
        confirmedOrders.release(order.orderId(), DemoData.WAREHOUSE_HCM, staff);
        return orders.startPicking(order.orderId(), staff);
    }

    private ShipmentHandover handover(OrderSummary order, UUID shipment, int units) {
        com.stockflow.support.ShipmentRows.ready(jdbc, tx, order.orderId(), shipment);
        return new ShipmentHandover(shipment, List.of(new ShipmentHandover.Line(order.lines().getFirst().lineId(), units)),
                java.time.Instant.now(), staff);
    }

    private static ErrorCode code(Throwable thrown) {
        assertThat(thrown).isInstanceOf(BusinessException.class);
        return ((BusinessException) thrown).errorCode();
    }

    // ------------------------------------------------------------------------------------------------------ tests

    @Test
    @DisplayName("prepaid, end to end: hold and resolve, split handover, one failed then redelivered, completed, closed; "
            + "the history names who and why")
    void prepaidEndToEnd() {
        // The buyer an e-invoice is issued to: a tax code and the e-mail its invoices go to (21 BR-06).
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE customer.customer SET tax_code = ? WHERE id = ?", "03" + (10_000_000
                    + java.util.concurrent.ThreadLocalRandom.current().nextInt(89_999_999)), customer);
            jdbc.update("INSERT INTO customer.customer_legal_profile (id, customer_id, registered_address, "
                    + "representative_name, representative_title, invoice_email, version, created_at) "
                    + "VALUES (gen_random_uuid(), ?, '1 Le Loi, TP HCM', 'Tran Van A', 'Director', ?, 0, NOW()) "
                    + "ON CONFLICT (customer_id) DO UPDATE SET invoice_email = EXCLUDED.invoice_email", customer,
                    "ke.toan@" + customer + ".example.com");
            // Its deliveries are invoiced below: a STANDARD product, quoted and invoiced at the day's rate. The
            // fixture's EXEMPT product makes a 0% line, which an e-invoice refuses at submit
            // (EINVOICE_TAX_EXEMPT_NOT_SUPPORTED).
            jdbc.update("UPDATE product.products SET tax_class = 'STANDARD' WHERE id = (SELECT product_id FROM "
                    + "product.customer_skus WHERE sku = ?)", sku);
        });
        OrderSummary order = picking(4);
        assertThat(order.status()).isEqualTo(OrderStatus.PICKING);

        assertThat(orders.putOnHold(order.orderId(), HoldReason.ADDRESS, "sai phường", staff).status())
                .isEqualTo(OrderStatus.ON_HOLD);
        assertThat(code(catchThrowable(() -> orders.putOnHold(order.orderId(), HoldReason.FRAUD, null, staff))))
                .isEqualTo(ErrorCode.ORDER_INVALID_TRANSITION);
        assertThat(code(catchThrowable(() -> orders.markPacked(order.orderId(), staff))))
                .isEqualTo(ErrorCode.ORDER_INVALID_TRANSITION);
        assertThat(orders.resolveHold(order.orderId(), "khách đã xác nhận", staff).status()).isEqualTo(OrderStatus.PICKING);
        assertThat(code(catchThrowable(() -> orders.resolveHold(order.orderId(), "again", staff))))
                .isEqualTo(ErrorCode.ORDER_NOT_ON_HOLD);

        UUID s1 = UUID.randomUUID();
        UUID s2 = UUID.randomUUID();
        assertThat(orders.recordHandover(order.orderId(), handover(order, s1, 1)).status())
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(orders.recordHandover(order.orderId(), handover(order, s1, 1)).status())
                .as("the same shipment again").isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(orders.markPacked(order.orderId(), staff).status()).as("a part left already (WF4-PF-NEXT)")
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        OrderSummary shipped = orders.recordHandover(order.orderId(), handover(order, s2, 3));
        assertThat(shipped.status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(shipped.lifecycle().shipments()).hasSize(2);
        assertThat(code(catchThrowable(() -> orders.recordDelivery(order.orderId(), staff))))
                .as("G4-Q5: an order with shipments is delivered per shipment").isEqualTo(ErrorCode.ORDER_DELIVERY_VIA_SHIPMENT);

        orders.recordShipmentDelivered(order.orderId(), s1, staff);
        // P7c (owner 12/12/2026, 17 BR-42, GT-9): no hold at a failed delivery - the order follows its shipments; P9
        // (GT-34): a failed delivery is no order status, the order stays SHIPPED.
        assertThat(orders.recordShipmentDeliveryFailed(order.orderId(), s2, DeliveryFailureReason.CUSTOMER_ABSENT, null,
                staff).status()).isEqualTo(OrderStatus.SHIPPED);
        OrderSummary delivered = orders.recordShipmentDelivered(order.orderId(), s2, staff);
        assertThat(delivered.status()).isEqualTo(OrderStatus.DELIVERED);
        assertThat(delivered.lifecycle().lines()).singleElement().satisfies(line -> {
            assertThat(line.shippedQuantity()).isEqualTo(4);
            assertThat(line.deliveredQuantity()).isEqualTo(4);
        });

        assertThat(settlements.complete(order.orderId())).as("inside the return window").isFalse();
        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.customer_order SET delivered_at = NOW() - interval '8 days' "
                + "WHERE id = ?", order.orderId()));
        assertThat(settlements.completionCandidates(0, 1000)).contains(order.orderId());
        // WF-05 plan 4, condition 5: both deliveries were drawn up as drafts (after commit); until the accountant
        // issues them the order stays DELIVERED.
        com.stockflow.support.Await.until("the drafts of both deliveries", Duration.ofSeconds(20),
                () -> jdbc.queryForObject("SELECT count(*) FROM invoicing.einvoice WHERE order_id = ? AND status = "
                        + "'DRAFT'", Long.class, order.orderId()) == 2);
        assertThat(settlements.complete(order.orderId())).as("its deliveries are not invoiced yet").isFalse();
        assertThat(statusOf(order)).isEqualTo(OrderStatus.DELIVERED);
        jdbc.queryForList("SELECT id FROM invoicing.einvoice WHERE order_id = ?", UUID.class, order.orderId())
                .forEach(invoice -> einvoices.issue(invoice, null, staff));
        // Issuing returns SUBMITTING; the provider is called on another thread (WF-05 E3).
        com.stockflow.support.Await.until("both invoices issued", Duration.ofSeconds(20),
                () -> jdbc.queryForObject("SELECT count(*) FROM invoicing.einvoice WHERE order_id = ? AND status = "
                        + "'ISSUED'", Long.class, order.orderId()) == 2);
        assertThat(settlements.complete(order.orderId())).isTrue();
        assertThat(statusOf(order)).isEqualTo(OrderStatus.COMPLETED);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.customer_order SET completed_at = NOW() - interval '31 days' "
                + "WHERE id = ?", order.orderId()));
        assertThat(settlements.close(order.orderId())).isTrue();
        assertThat(statusOf(order)).isEqualTo(OrderStatus.CLOSED);

        List<OrderStatusChange> history = orders.history(order.orderId());
        // P7c (owner 12/12/2026, BR-42): the failed delivery holds nothing; P9 (GT-34): nor is it a step of the order -
        // SHIPPED, then DELIVERED once the carrier delivered after all.
        assertThat(history).extracting(OrderStatusChange::to).containsExactly(OrderStatus.DRAFT,
                OrderStatus.PENDING_CONTRACT, OrderStatus.PENDING_PAYMENT, OrderStatus.CONFIRMED, OrderStatus.READY_TO_FULFILL, OrderStatus.PICKING, OrderStatus.ON_HOLD,
                OrderStatus.PICKING, OrderStatus.PARTIALLY_FULFILLED, OrderStatus.SHIPPED, OrderStatus.DELIVERED,
                OrderStatus.COMPLETED, OrderStatus.CLOSED);
        // The first two entries are the contract's: the order drafted, then waiting for its contract.
        assertThat(history.get(6).reason()).isEqualTo("ADDRESS: sai phường");
        assertThat(history.get(6).actorId()).isEqualTo(staff);
        assertThat(history.get(7).reason()).isEqualTo("HOLD_RESOLVED_ADDRESS: khách đã xác nhận");
        assertThat(history.get(12).actorId()).as("closed by the system").isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.order_hold WHERE order_id = ? AND reason = 'ADDRESS' "
                + "AND note = 'sai phường' AND raised_by = ? AND resolved_at IS NOT NULL", Long.class, order.orderId(), staff))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.order_hold WHERE order_id = ? AND reason = "
                + "'DELIVERY_FAILED'", Long.class, order.orderId())).as("no DELIVERY_FAILED hold (P7c)").isZero();
    }

    @Test
    @DisplayName("4B-10 (17 §4.6 step 21): a contract order completes only once its installments are paid - the settlement "
            + "leaves it DELIVERED while one owes, the receipt lets it complete (it never completed before: its paid "
            + "amount stayed 0); its contract goes SIGNED -> COMPLETED in the same transaction (14 §5.2), on the real "
            + "rows, and is final")
    void completesOnlyOncePaid() {
        // Everything after delivery, on the customer's credit: a limit above zero (15 BR-12).
        customers.saveCreditTerms(new com.stockflow.customer.api.SaveCreditTermsCommand(customer,
                new java.math.BigDecimal("50000000"), 30, "test terms", staff, null));
        CustomerSkuRows.stock(jdbc, tx, sku, 2);
        UUID orderId = confirmedOrders.signed(customer, List.of(new com.stockflow.order.internal.service.SalesContracts
                .Installment("After delivery", "AFTER_DELIVERY", null, new java.math.BigDecimal("100"), 30, null)),
                ConfirmedOrders.Line.units(sku, 2, PRICE)).orderId();
        placed.add(orderId);
        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.CONFIRMED);
        confirmedOrders.release(orderId, DemoData.WAREHOUSE_HCM, staff);
        orders.startPicking(orderId, staff);
        orders.markPacked(orderId, staff);
        orders.markShipped(orderId, null, staff);
        assertThat(orders.recordDelivery(orderId, staff).status()).isEqualTo(OrderStatus.DELIVERED);
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.customer_order SET delivered_at = NOW() - interval '8 days' WHERE id = ?", orderId));

        assertThat(settlements.completionCandidates(0, 1000)).as("the query cannot tell who owes (payment's to say)")
                .contains(orderId);
        assertThat(settlements.complete(orderId)).as("the installment after delivery is unpaid").isFalse();
        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.DELIVERED);
        assertThat(contractOf(orderId)).as("the contract waits with its order").containsEntry("status", "SIGNED")
                .containsEntry("completed", false);

        // Reached by the delivery (payment reads OrderDelivered after commit); the customer pays it.
        UUID installment = jdbc.queryForObject("SELECT id FROM payment.installment WHERE order_id = ?", UUID.class,
                orderId);
        com.stockflow.support.Await.until("the installment reached", Duration.ofSeconds(15), () -> "DUE".equals(
                jdbc.queryForObject("SELECT status FROM payment.installment WHERE id = ?", String.class, installment)));
        confirmedOrders.pay(customer, installment, jdbc.queryForObject(
                "SELECT amount FROM payment.installment WHERE id = ?", java.math.BigDecimal.class, installment));

        assertThat(settlements.complete(orderId)).as("paid in full").isTrue();
        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.COMPLETED);
        // WF-05 fix plan, sections 4 and 7: the contract completed with the order - read from the table, not a mock.
        assertThat(contractOf(orderId)).containsEntry("status", "COMPLETED").containsEntry("completed", true);
        assertThat(jdbc.queryForObject("SELECT c.completed_at = o.completed_at FROM ordering.sales_contract c JOIN "
                + "ordering.customer_order o ON o.id = c.order_id WHERE o.id = ?", Boolean.class, orderId))
                .as("one moment, one transaction").isTrue();
        assertThat(settlements.complete(orderId)).as("completed once").isFalse();
        // COMPLETED is the end of a contract (tg_sales_contract_transition): the table refuses to reopen it, or to
        // take back when it completed.
        assertThat(catchThrowable(() -> tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.sales_contract SET status = 'SIGNED', completed_at = NULL WHERE order_id = ?", orderId))))
                .isInstanceOf(DataAccessException.class);
        assertThat(catchThrowable(() -> tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.sales_contract SET completed_at = NULL WHERE order_id = ?", orderId))))
                .isInstanceOf(DataAccessException.class);
        assertThat(contractOf(orderId)).containsEntry("status", "COMPLETED");
    }

    /** The order's live contract as the table has it. */
    private Map<String, Object> contractOf(UUID orderId) {
        return jdbc.queryForMap("SELECT status, completed_at IS NOT NULL AS completed FROM ordering.sales_contract "
                + "WHERE order_id = ? AND status <> 'CANCELLED'", orderId);
    }

    @Test
    @DisplayName("split, RTM-RETURNED-PARTIAL: one shipment delivered, the other failed and returned - its unit not "
            + "closed on the carrier's word (Q-7), the order PARTIALLY_FULFILLED with no hold (never DELIVERED as a whole), and "
            + "the rest is not closed by hand while the failure's case is open (P7a, 17 §4.8 step 33)")
    void oneDeliveredOneReturned() {
        OrderSummary order = picking(3);
        orders.markPacked(order.orderId(), staff);
        UUID s1 = UUID.randomUUID();
        UUID s2 = UUID.randomUUID();
        orders.recordHandover(order.orderId(), handover(order, s1, 2));
        orders.recordHandover(order.orderId(), handover(order, s2, 1));
        orders.recordShipmentDelivered(order.orderId(), s1, staff);
        orders.recordShipmentDeliveryFailed(order.orderId(), s2, DeliveryFailureReason.DAMAGED, "vỡ thùng", staff);
        OrderSummary back = orders.recordShipmentReturned(order.orderId(), s2, staff);
        assertThat(back.status()).as("one delivered, one back").isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(back.lifecycle().holdReason()).isNull();
        assertThat(jdbc.queryForList("SELECT reason FROM ordering.order_hold WHERE order_id = ? AND resolved_at IS NULL",
                String.class, order.orderId())).isEmpty();
        // WF-05 Q-7 (L-I8): the carrier's word closes nothing - the unit is on its way back, neither owed again nor
        // closed; its return receipt closes and settles it (DeliveryFailureGoodsReceivedTest, OrderDeliveredInFullTest).
        assertThat(jdbc.queryForObject("SELECT cancelled_quantity FROM ordering.order_line WHERE order_id = ?",
                Integer.class, order.orderId())).as("nothing closed on the report").isZero();
        assertThat(jdbc.queryForObject("SELECT units_closed_at IS NULL FROM ordering.order_shipment WHERE id = ?",
                Boolean.class, s2)).as("the shipment still holds its unit").isTrue();
        assertThat(orders.remainderClosures(order.orderId())).as("nothing settled before the receipt").isEmpty();
        // P7a (17 §4.8 step 33, §4.15 step 67; GT-2): the failure opened its case at once, whatever the reason - Sales
        // decide or terminate it; the ordinary closure of the rest is refused while it is open.
        assertThat(code(catchThrowable(() -> orders.closeRemainder(order.orderId(), CancellationReasonCode.OTHER,
                "khách không lấy lại", staff)))).as("the open case decides the rest")
                .isEqualTo(ErrorCode.ORDER_DELIVERY_FAILURE_USE_DECISION);
        assertThat(statusOf(order.orderId())).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
    }

    @Test
    @DisplayName("a cancellation request made while picking closes as EXPIRED once part is handed over (E2E QA "
            + "2026-10-21: it stayed pending for good); the customer sees the request and why it closed")
    void cancellationRequestAfterPartialShipment() {
        OrderSummary order = picking(2);
        CancellationOutcome asked = orders.cancelOwn(order.orderId(), customer, CancellationReasonCode.CUSTOMER_REQUEST,
                "đổi ý", staff);
        assertThat(asked.result()).isEqualTo(CancellationOutcome.Result.REQUESTED);
        CustomerOrders.Detail pending = customerOrders.myOrder(customer, order.orderId());
        assertThat(pending.cancellationRequest()).satisfies(r -> {
            assertThat(r.status()).isEqualTo("PENDING");
            assertThat(r.reasonCode()).isEqualTo(CancellationReasonCode.CUSTOMER_REQUEST);
            assertThat(r.note()).isEqualTo("đổi ý");
            assertThat(r.decidedAt()).isNull();
        });
        assertThat(pending.allowedActions().requestCancellation()).as("one request at a time").isFalse();
        assertThat(customerOrders.myOrders(customer, new CustomerOrders.Query(0, 50, List.of(), null, null, null, null))
                .items()).filteredOn(card -> card.orderId().equals(order.orderId()))
                .singleElement().satisfies(card -> assertThat(card.cancellationRequestStatus()).isEqualTo("PENDING"));

        orders.recordHandover(order.orderId(), handover(order, UUID.randomUUID(), 1));
        assertThat(customerOrders.myOrder(customer, order.orderId()).cancellationRequest()).satisfies(r -> {
            assertThat(r.status()).isEqualTo("EXPIRED");
            assertThat(r.decisionNote()).isEqualTo("Closed: the order is PARTIALLY_FULFILLED and can no longer be "
                    + "cancelled; ask for a return instead.");
            assertThat(r.decidedAt()).isNotNull();
        });
        assertThat(code(catchThrowable(() -> cancellationRequests.approve(order.orderId(), asked.requestId(), null,
                "ok", staff)))).isEqualTo(ErrorCode.ORDER_CANCELLATION_REQUEST_NOT_PENDING);
        assertThat(code(catchThrowable(() -> cancellationRequests.reject(order.orderId(), asked.requestId(),
                "Một phần đã giao cho hãng", staff)))).isEqualTo(ErrorCode.ORDER_CANCELLATION_REQUEST_NOT_PENDING);
        assertThat(code(catchThrowable(() -> orders.cancelOwn(order.orderId(), customer,
                CancellationReasonCode.CUSTOMER_REQUEST, null, staff)))).isEqualTo(ErrorCode.ORDER_NOT_CANCELLABLE);
        assertThat(customerOrders.myOrder(customer, order.orderId()).allowedActions())
                .isEqualTo(new CustomerOrders.AllowedActions(false, false));
    }

    @Test
    @DisplayName("hold while partly shipped: deliveries are still recorded; handover waits; resolved, partial")
    void holdWhilePartlyShipped() {
        OrderSummary order = picking(3);
        UUID s1 = UUID.randomUUID();
        orders.recordHandover(order.orderId(), handover(order, s1, 1));
        assertThat(orders.putOnHold(order.orderId(), HoldReason.INVENTORY, "thiếu 2 bộ", staff).lifecycle()
                .statusBeforeHold()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(orders.recordShipmentDelivered(order.orderId(), s1, staff).status()).isEqualTo(OrderStatus.ON_HOLD);
        assertThat(code(catchThrowable(() -> orders.recordHandover(order.orderId(), handover(order, UUID.randomUUID(), 2)))))
                .isEqualTo(ErrorCode.ORDER_INVALID_TRANSITION);
        assertThat(code(catchThrowable(() -> orders.closeRemainder(order.orderId(), CancellationReasonCode.OUT_OF_STOCK,
                null, staff)))).isEqualTo(ErrorCode.ORDER_INVALID_TRANSITION);
        assertThat(orders.resolveHold(order.orderId(), "đủ hàng", staff).status())
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
    }

    @Test
    @DisplayName("whole order without shipments: shipped, failed - still SHIPPED (P9, GT-34) - delivered over the old "
            + "endpoint path")
    void wholeOrderWithoutShipments() {
        OrderSummary order = picking(2);
        orders.markPacked(order.orderId(), staff);
        orders.markShipped(order.orderId(), null, staff);
        assertThat(code(catchThrowable(() -> orders.putOnHold(order.orderId(), HoldReason.ADDRESS, null, staff))))
                .as("after handover a hold is no help: the carrier has it").isEqualTo(ErrorCode.ORDER_INVALID_TRANSITION);
        OrderSummary failed = orders.recordDeliveryFailure(order.orderId(), DeliveryFailureReason.WRONG_ADDRESS, null,
                staff);
        assertThat(failed.status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(failed.lifecycle().deliveryFailureReason()).isNull();
        assertThat(orders.recordDelivery(order.orderId(), staff).status()).isEqualTo(OrderStatus.DELIVERED);
        assertThat(orders.recordDelivery(order.orderId(), staff).status()).as("idempotent").isEqualTo(OrderStatus.DELIVERED);
    }

    // ---- WF4-PF-STATUS (owner decision 2026-11-12, kltn-docs 08 §4.4 step 8) -------------------------------------

    @Test
    @DisplayName("WF4-PF-STATUS: completed in part at the check station - PARTIALLY_FULFILLED at once, the customer sees "
            + "it in preparation and not shipped; nothing handed over and nothing labelled: no rest to close; the part "
            + "handed over - still PARTIALLY_FULFILLED, in transit; the rest packed - still PARTIALLY_FULFILLED "
            + "(WF4-PF-NEXT); handed over - SHIPPED")
    void completedInPartThenTheRest() {
        OrderSummary order = picking(4);
        OrderSummary partial = orders.markPartlyPacked(order.orderId(), staff);
        assertThat(partial.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(partial.lifecycle().shipments()).as("nothing handed over yet").isEmpty();
        assertThat(orders.markPartlyPacked(order.orderId(), staff).status()).as("again: nothing changes")
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        CustomerOrders.Detail seen = customerOrders.myOrder(customer, order.orderId());
        assertThat(seen.statusGroup()).as("17 §5.2: Đang chuẩn bị").isEqualTo(CustomerOrders.StatusGroup.PREPARING);
        assertThat(seen.deliveryState()).isEqualTo(CustomerOrders.DeliveryState.NOT_SHIPPED);
        assertThat(card(order.orderId()).deliveryState()).as("the list row too")
                .isEqualTo(CustomerOrders.DeliveryState.NOT_SHIPPED);
        assertThat(code(catchThrowable(() -> orders.closeRemainder(order.orderId(), CancellationReasonCode.OUT_OF_STOCK,
                null, staff)))).as("no part to deliver: nothing handed over, nothing labelled")
                .isEqualTo(ErrorCode.ORDER_INVALID_TRANSITION);

        UUID s1 = UUID.randomUUID();
        UUID s2 = UUID.randomUUID();
        assertThat(orders.recordHandover(order.orderId(), handover(order, s1, 1)).status())
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(customerOrders.myOrder(customer, order.orderId()).deliveryState())
                .isEqualTo(CustomerOrders.DeliveryState.IN_TRANSIT);
        assertThat(card(order.orderId()).deliveryState()).isEqualTo(CustomerOrders.DeliveryState.IN_TRANSIT);
        assertThat(orders.markPacked(order.orderId(), staff).status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(orders.recordHandover(order.orderId(), handover(order, s2, 3)).status())
                .isEqualTo(OrderStatus.SHIPPED);
        assertThat(orders.history(order.orderId())).extracting(OrderStatusChange::to).endsWith(OrderStatus.PICKING,
                OrderStatus.PARTIALLY_FULFILLED, OrderStatus.SHIPPED);
    }

    @Test
    @DisplayName("WF4-PF-NEXT: completed in part, the rest packed in full before anything left - PACKED (17 §5.1 "
            + "\"phần còn lại kiểm đủ\"); both parts handed over - PARTIALLY_FULFILLED, then SHIPPED")
    void completedInPartThenTheRestBeforeAnythingLeft() {
        OrderSummary order = picking(4);
        orders.markPartlyPacked(order.orderId(), staff);
        assertThat(orders.markPacked(order.orderId(), staff).status()).isEqualTo(OrderStatus.PACKED);
        assertThat(orders.recordHandover(order.orderId(), handover(order, UUID.randomUUID(), 1)).status())
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(orders.recordHandover(order.orderId(), handover(order, UUID.randomUUID(), 3)).status())
                .isEqualTo(OrderStatus.SHIPPED);
        assertThat(orders.history(order.orderId())).extracting(OrderStatusChange::to).endsWith(OrderStatus.PICKING,
                OrderStatus.PARTIALLY_FULFILLED, OrderStatus.PACKED, OrderStatus.PARTIALLY_FULFILLED,
                OrderStatus.SHIPPED);
    }

    @Test
    @DisplayName("WF4-PF-STATUS: completed in part - not cancelled, by staff or on the customer's request; held and "
            + "resolved back to PARTIALLY_FULFILLED; the part handed over, the rest closed: SHIPPED")
    void cancellationAndHoldWhenCompletedInPart() {
        OrderSummary order = picking(3);
        orders.markPartlyPacked(order.orderId(), staff);
        assertThat(code(catchThrowable(() -> WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, () -> orders.cancel(
                order.orderId(), "TEST"))))).isEqualTo(ErrorCode.ORDER_NOT_CANCELLABLE);
        assertThat(code(catchThrowable(() -> orders.cancelOwn(order.orderId(), customer,
                CancellationReasonCode.CUSTOMER_REQUEST, null, staff)))).isEqualTo(ErrorCode.ORDER_NOT_CANCELLABLE);
        assertThat(customerOrders.myOrder(customer, order.orderId()).allowedActions().requestCancellation()).isFalse();

        assertThat(orders.putOnHold(order.orderId(), HoldReason.ADDRESS, "sai phường", staff).lifecycle()
                .statusBeforeHold()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(code(catchThrowable(() -> orders.markPartlyPacked(order.orderId(), staff))))
                .isEqualTo(ErrorCode.ORDER_INVALID_TRANSITION);
        assertThat(code(catchThrowable(() -> orders.recordHandover(order.orderId(),
                handover(order, UUID.randomUUID(), 1))))).isEqualTo(ErrorCode.ORDER_INVALID_TRANSITION);
        assertThat(orders.resolveHold(order.orderId(), "đúng địa chỉ", staff).status())
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);

        orders.recordHandover(order.orderId(), handover(order, UUID.randomUUID(), 2));
        OrderSummary closed = orders.closeRemainder(order.orderId(), CancellationReasonCode.OUT_OF_STOCK, null, staff);
        assertThat(closed.status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(jdbc.queryForObject("SELECT cancelled_quantity FROM ordering.order_line WHERE order_id = ?",
                Integer.class, order.orderId())).as("the shortfall only").isEqualTo(1);
        // WF4-CLOSE-HIST-SCHEMA: the closure is a row of its own - never a from = to row of the status history - and the
        // table is append-only.
        assertThat(orders.remainderClosures(order.orderId())).singleElement().satisfies(closure -> {
            assertThat(closure.reasonCode()).isEqualTo(CancellationReasonCode.OUT_OF_STOCK);
            assertThat(closure.note()).isNull();
            assertThat(closure.closedBy()).isEqualTo(staff);
            assertThat(closure.closedAt()).isNotNull();
        });
        assertThat(orders.history(order.orderId())).noneMatch(change -> change.from() == change.to());
        assertThat(catchThrowable(() -> jdbc.update("UPDATE ordering.order_remainder_closure SET note = 'x' "
                + "WHERE order_id = ?", order.orderId()))).hasMessageContaining("append-only");
    }

    @Test
    @DisplayName("WF4-PF-STATUS / WF4-PF-NEXT with a delivery schedule (17 §4.5, BR-29): batch 1 completed in part - "
            + "PARTIALLY_FULFILLED; batch 2 not released while batch 1 is not all handed over; batch 1's rest packed and "
            + "handed over - PARTIALLY_FULFILLED throughout; batch 2 released and packed in full - still "
            + "PARTIALLY_FULFILLED; handed over before its window opens, which blocks nothing - SHIPPED")
    void completedInPartWithADeliverySchedule() {
        CustomerSkuRows.Issued pairs = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        CustomerSkuRows.stock(jdbc, tx, pairs.sku(), 8);
        UUID orderId = confirmedOrders.pay(confirmedOrders.signedInBatches(customer, 2,
                ConfirmedOrders.Line.cartons(pairs, 4, PRICE))).orderId();
        placed.add(orderId);
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.customer_order SET allow_partial_shipment = TRUE WHERE id = ?", orderId));
        confirmedOrders.release(orderId, DemoData.WAREHOUSE_HCM, staff);
        OrderSummary order = orders.startPicking(orderId, staff);
        List<UUID> batches = jdbc.queryForList("""
                SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? ORDER BY b.seq""", UUID.class, orderId);

        // Batch 1 (2 cartons, 4 pieces): one carton removed at the check station, the other completed in part.
        assertThat(orders.markPartlyPacked(orderId, staff).status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(code(catchThrowable(() -> releaseNext(orderId)))).as("batch 1 is still in the warehouse")
                .isEqualTo(ErrorCode.DELIVERY_BATCH_NOT_NEXT);
        UUID s1 = UUID.randomUUID();
        assertThat(orders.recordHandover(orderId, handover(order, s1, 2)).status())
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(code(catchThrowable(() -> releaseNext(orderId)))).as("batch 1 is not all handed over")
                .isEqualTo(ErrorCode.DELIVERY_BATCH_NOT_NEXT);

        // Batch 1's rest: packed in full, handed over - batch 2 still to come; a part left, so never PACKED again.
        assertThat(orders.markPacked(orderId, staff).status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(orders.recordHandover(orderId, handover(order, UUID.randomUUID(), 2)).status())
                .isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(jdbc.queryForList("SELECT DISTINCT delivery_batch_id FROM ordering.order_shipment WHERE order_id = ?",
                UUID.class, orderId)).containsExactly(batches.get(0));

        // Batch 2: released while PARTIALLY_FULFILLED, packed in full, handed over before its window opens - the start
        // of the window is no handover condition: no refusal, no warning (owner decision 02/12/2026 evening).
        assertThat(releaseNext(orderId).status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        assertThat(orders.markPacked(orderId, staff).status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        UUID s3 = UUID.randomUUID();
        assertThat(orders.handoverBlocks(List.of(orderId), java.time.Instant.now())).isEmpty();
        assertThat(orders.recordHandover(orderId, handover(order, s3, 4)).status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(jdbc.queryForObject("SELECT delivery_batch_id FROM ordering.order_shipment WHERE id = ?", UUID.class,
                s3)).isEqualTo(batches.get(1));
    }

    private OrderSummary releaseNext(UUID orderId) {
        return WithCurrentUser.call(confirmedOrders.sales(), DataScope.ALL,
                () -> releases.release(orderId, DemoData.WAREHOUSE_HCM, staff));
    }

    private CustomerOrders.Card card(UUID orderId) {
        return customerOrders.myOrders(customer, new CustomerOrders.Query(0, 50, List.of(), null, null, null, null))
                .items().stream().filter(c -> c.orderId().equals(orderId)).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("the database refuses a jump the state machine does not have, and holds the same edges")
    void triggerRefusesJumps() {
        OrderSummary order = place(2);
        Throwable jump = catchThrowable(() -> tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.customer_order SET status = 'SHIPPED', shipped_at = NOW() WHERE id = ?", order.orderId())));
        assertThat(jump).isInstanceOf(DataAccessException.class).hasMessageContaining("cannot move from CONFIRMED to SHIPPED");
        assertThat(jdbc.queryForList("SELECT from_status || '>' || to_status FROM ordering.order_status_transition",
                String.class)).containsExactlyInAnyOrderElementsOf(OrderStatus.edges())
                .as("TT-4, V20261201000100: a voided refund reopens a refunded order")
                .contains("REFUNDED>RETURNED", "PARTIALLY_REFUNDED>RETURNED")
                .as("P9, V20270402001000: nothing moves into DELIVERY_FAILED")
                .noneMatch(edge -> edge.endsWith(">DELIVERY_FAILED"));
    }

    @Test
    @DisplayName("concurrent transitions are serialised by the row lock: two holds, one wins; pack against cancel, "
            + "one wins; the same handover twice, one shipment")
    void concurrentTransitions() throws Exception {
        OrderSummary holdRace = picking(2);
        List<Object> holds = race(() -> orders.putOnHold(holdRace.orderId(), HoldReason.FRAUD, null, staff),
                () -> orders.putOnHold(holdRace.orderId(), HoldReason.PAYMENT, null, staff));
        assertThat(holds).filteredOn(OrderSummary.class::isInstance).hasSize(1);
        assertThat(holds).filteredOn(BusinessException.class::isInstance).singleElement()
                .satisfies(e -> assertThat(code((Throwable) e)).isEqualTo(ErrorCode.ORDER_INVALID_TRANSITION));

        OrderSummary packRace = picking(2);
        List<Object> packOrCancel = race(() -> orders.markPacked(packRace.orderId(), staff),
                () -> WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, () -> orders.cancel(packRace.orderId(),
                        new com.stockflow.order.api.CancelOrderCommand(CancellationReasonCode.OUT_OF_STOCK, null, null,
                                staff))));
        // LC-HUY: PACKED -> CANCELLED is an edge now (a packed order no truck has loaded is cancelled), so the row lock may
        // serialise them as pack, then cancel - both succeed and the order ends CANCELLED - or as cancel, then pack - the
        // pack is refused. Never pack winning last over a cancellation.
        List<Object> done = packOrCancel.stream().filter(OrderSummary.class::isInstance).toList();
        List<Object> refused = packOrCancel.stream().filter(BusinessException.class::isInstance).toList();
        assertThat(done.size() + refused.size()).isEqualTo(2);
        if (refused.isEmpty()) {
            assertThat(statusOf(packRace)).as("packed first, then cancelled").isEqualTo(OrderStatus.CANCELLED);
        } else {
            assertThat(refused).singleElement()
                    .satisfies(e -> assertThat(code((Throwable) e)).isIn(ErrorCode.ORDER_CANCELLED,
                            ErrorCode.ORDER_NOT_CANCELLABLE));
        }
        assertThat(statusOf(packRace)).isIn(OrderStatus.PACKED, OrderStatus.CANCELLED);

        OrderSummary handoverRace = picking(2);
        UUID shipment = UUID.randomUUID();
        List<Object> handovers = race(() -> orders.recordHandover(handoverRace.orderId(), handover(handoverRace, shipment, 1)),
                () -> orders.recordHandover(handoverRace.orderId(), handover(handoverRace, shipment, 1)));
        assertThat(handovers).allMatch(OrderSummary.class::isInstance);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.order_shipment WHERE order_id = ?", Long.class,
                handoverRace.orderId())).isEqualTo(1);
    }

    @Test
    @DisplayName("a closure of one order leaves it SHIPPED; its last shipment then fails and comes back: its unit "
            + "waits for its return receipt (Q-7) - nothing closed on the report - and the order is PARTIALLY_FULFILLED "
            + "(SHIPPED -> PARTIALLY_FULFILLED - P9: the failure left it SHIPPED - checked by tg_order_status_transition); "
            + "the rest is not closed by "
            + "hand while the failure's case is open (P7a)")
    void secondClosureIsNotLost() {
        OrderSummary order = picking(4);
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        orders.recordHandover(order.orderId(), handover(order, a, 1));
        orders.recordHandover(order.orderId(), handover(order, b, 1));
        orders.recordShipmentDelivered(order.orderId(), a, staff);
        assertThat(orders.closeRemainder(order.orderId(), CancellationReasonCode.OUT_OF_STOCK, null, staff).status())
                .isEqualTo(OrderStatus.SHIPPED);
        orders.recordShipmentDeliveryFailed(order.orderId(), b, DeliveryFailureReason.LOST, null, staff);
        assertThat(orders.recordShipmentReturned(order.orderId(), b, staff).status())
                .as("one delivered, one back").isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        // WF-05 Q-7: the one that came back is closed by its return receipt, not by the report.
        assertThat(orders.remainderClosures(order.orderId())).as("only the first closure so far").hasSize(1);
        assertThat(jdbc.queryForObject("SELECT cancelled_quantity FROM ordering.order_line WHERE order_id = ?",
                Integer.class, order.orderId())).as("two pieces closed by the first closure").isEqualTo(2);
        // P7a (GT-2): a LOST failure opens its case too, and the open case refuses the ordinary closure.
        assertThat(code(catchThrowable(() -> orders.closeRemainder(order.orderId(), CancellationReasonCode.OTHER,
                "hàng thất lạc", staff)))).as("the open case decides the rest")
                .isEqualTo(ErrorCode.ORDER_DELIVERY_FAILURE_USE_DECISION);
        assertThat(orders.remainderClosures(order.orderId())).as("a refused closure leaves no row").hasSize(1);
    }

    /** Both calls released at once, each in its own transaction; what each returned or threw. */
    private List<Object> race(Callable<Object> first, Callable<Object> second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Object>> results = new ArrayList<>();
            for (Callable<Object> call : List.of(first, second)) {
                results.add(pool.submit(() -> {
                    start.await();
                    try {
                        return tx.execute(s -> {
                            try {
                                return call.call();
                            } catch (RuntimeException e) {
                                throw e;
                            } catch (Exception e) {
                                throw new IllegalStateException(e);
                            }
                        });
                    } catch (BusinessException refused) {
                        return refused;
                    }
                }));
            }
            start.countDown();
            List<Object> out = new ArrayList<>();
            for (Future<Object> result : results) {
                out.add(result.get());
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }
}
