package com.stockflow.invoicing.internal.service;

import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.contracts.ShipmentStatusChanged;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.invoicing.internal.domain.EInvoice;
import com.stockflow.invoicing.internal.domain.EInvoiceLine;
import com.stockflow.invoicing.internal.domain.EInvoiceStatus;
import com.stockflow.order.api.DeliveredShipments;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.ShipmentHandover;
import com.stockflow.order.internal.domain.WindowChangeReason;
import com.stockflow.order.internal.service.DeliveryBatchService;
import com.stockflow.order.internal.service.OrderOperations;
import com.stockflow.order.internal.service.OrderReleases;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.order.internal.service.ShippingAddressChanges;
import com.stockflow.support.Await;
import com.stockflow.support.ChatRows;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.ShipmentRows;
import com.stockflow.support.TestUsers;
import com.stockflow.support.VatOfTheDay;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * HOP-DONG-API-2 §C3.3, the surcharge on the e-invoice end to end, against the real order, payment and invoicing
 * modules: an address change after signing with a surcharge opens the fee item of surcharge + VAT (payment), and the
 * order's first original carries the surcharge whole as one {@code ADDRESS_CHANGE_FEE} line at the rate fixed on the
 * change - the next original none; two changes are a line each, each with the VAT its fee item collected, so the
 * invoice states what was collected (BE-2 review m2); an original reduced in full for a failed delivery leaves it to
 * the next original; a surcharge of 0 opens nothing and invoices nothing.
 *
 * <p>The rates are read, never assumed ({@link VatOfTheDay}: STANDARD is 8% through 2026, 10% after). The case of a
 * rest invoice carrying the surcharge after every shipment came back is the e-invoice drafts' own
 * ({@code EInvoiceDraftsTest#theRestInvoiceCarriesTheSurchargeNoDeliveryCarried}): bringing every shipment back
 * through carrier returns and return receipts is another flow's test.</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false",
        "stockflow.notification.email.customer.einvoice-enabled=false"})
class AddressChangeSurchargeInvoiceIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(20);
    private static final long PRICE = 2_000;

    @Autowired com.stockflow.order.internal.service.ShippingAddressChanges addressChanges;
    @Autowired OrderService orders;
    @Autowired OrderOperations operations;
    @Autowired CustomerService customers;
    @Autowired DeliveredShipments shipments;
    @Autowired EInvoiceIssuance issuance;
    @Autowired EInvoiceQueryService queries;
    @Autowired com.stockflow.inventory.api.InventoryService inventory;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired ApplicationContext context;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;

    private ConfirmedOrders confirmedOrders;
    private UUID customer;
    private UUID staff;
    private UUID accountant;
    private CustomerSkuRows.Issued sku;
    private UUID orderId;
    private BigDecimal standard;

    @BeforeEach
    void aCustomerWithCreditAndALegalProfile() {
        confirmedOrders = new ConfirmedOrders(context);
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        staff = tx.execute(s -> ReferenceRows.user(entityManager));
        accountant = tx.execute(s -> ReferenceRows.user(entityManager));
        confirmedOrders.legalProfile(customer);
        String taxCode = "03" + (10_000_000 + ThreadLocalRandom.current().nextInt(89_999_999));
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE customer.customer SET tax_code = ? WHERE id = ?", taxCode, customer);
            jdbc.update("UPDATE customer.customer_legal_profile SET invoice_email = ? WHERE customer_id = ?",
                    "ke.toan@" + customer + ".example.com", customer);
            jdbc.update("""
                    INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by,
                                                         approved_at)
                    VALUES (?, ?, 10000000000, 30, ?, NOW())""", Identifiers.newId(), customer, accountant);
        });
        sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50, "STANDARD", true);
        CustomerSkuRows.stock(jdbc, tx, sku.sku(), 4 * 50);
        standard = VatOfTheDay.standard(jdbc);
    }

    @AfterEach
    void putTheStockBack() {
        if (orderId == null) {
            return;
        }
        WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, () -> jdbc.queryForList(
                "SELECT id FROM inventory.stock_reservation WHERE order_id = ? AND status = 'HELD'", UUID.class, orderId)
                .forEach(reservation -> inventory.release(reservation, "MANUAL_OVERRIDE")));
    }

    // ---- fixtures -----------------------------------------------------------------------------------------------------

    /** Two cartons a batch, at the day's STANDARD rate; 40% on signing (paid), 60% after batch 1. CONFIRMED. */
    private void signed(int batches) {
        ConfirmedOrders.Signed signed = confirmedOrders.sign(confirmedOrders.draft(customer,
                List.of(ConfirmedOrders.Line.cartons(sku, 2 * batches, PRICE).withTax(standard))), List.of(
                new SalesContracts.Installment("Deposit", "ON_SIGNING", null, new BigDecimal("40"), 0, null),
                new SalesContracts.Installment("After batch 1", "AFTER_DELIVERY", null, new BigDecimal("60"), 30, 1)),
                batches);
        orderId = signed.orderId();
        confirmedOrders.pay(signed);
    }

    /** Sales moves the delivery to another of the customer's addresses, with their consent in chat. */
    private void changeAddress(String line1, long surcharge) {
        CurrentUser sales = confirmedOrders.sales();
        UUID address = customers.addAddress(customer, sales.userId(), true, new SaveAddressCommand("SHIPPING",
                "Kho " + line1, "0907654321", line1, null, "26737", "Da Kao", "79", "Ho Chi Minh", "VN", null, false,
                null)).addressId();
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        WithCurrentUser.call(sales, DataScope.ALL, () -> operations.changeShippingAddress(sales, orderId,
                new ShippingAddressChanges.AddressChange(address, "Khach doi kho nhan", null, consent)));
        // Owner decision 18/12/2026: the surcharge is the Accountant's, entered after the change.
        UUID change = jdbc.queryForObject("SELECT id FROM ordering.order_address_change WHERE order_id = ? "
                + "ORDER BY changed_at DESC, id DESC LIMIT 1", UUID.class, orderId);
        WithCurrentUser.call(sales, DataScope.ALL, () -> addressChanges.enterSurcharge(orderId, change,
                BigDecimal.valueOf(surcharge), sales.userId()));
    }

    private List<BigDecimal> feeItems() {
        return jdbc.queryForList("""
                SELECT amount FROM payment.installment WHERE order_id = ? AND milestone = 'ADDRESS_CHANGE_FEE'
                 ORDER BY seq""", BigDecimal.class, orderId);
    }

    /** The batch in flight released, picked, packed, handed over on a shipment of its own and delivered. */
    private UUID deliverNextBatch(boolean first) {
        if (first) {
            confirmedOrders.release(orderId, DemoData.WAREHOUSE_HCM, staff);
        } else {
            WithCurrentUser.call(confirmedOrders.sales(), DataScope.ALL,
                    () -> context.getBean(OrderReleases.class).release(orderId, DemoData.WAREHOUSE_HCM, staff));
            // Batch 2's window moved to today with the customer's consent, so it may leave now.
            UUID secondBatch = jdbc.queryForObject("""
                    SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                     WHERE c.order_id = ? AND b.seq = 2""", UUID.class, orderId);
            LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);
            UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
            WithCurrentUser.call(confirmedOrders.sales(), DataScope.ALL, () -> context
                    .getBean(DeliveryBatchService.class).changeWindow(confirmedOrders.sales(), orderId, secondBatch,
                            new DeliveryBatchService.WindowChange(today, today.plusDays(2),
                                    WindowChangeReason.CUSTOMER_REQUEST, "The customer takes it now", null, consent)));
        }
        if (first) {
            orders.startPicking(orderId, staff);
        }
        orders.markPacked(orderId, staff);
        OrderSummary order = orders.findById(orderId).orElseThrow();
        UUID shipment = ShipmentRows.ready(jdbc, tx, orderId, UUID.randomUUID());
        orders.recordHandover(orderId, new ShipmentHandover(shipment,
                List.of(new ShipmentHandover.Line(order.lines().getFirst().lineId(), 2 * 50)), Instant.now(), staff));
        orders.recordShipmentDelivered(orderId, shipment, staff);
        return shipment;
    }

    private List<UUID> originalsOf(UUID shipment) {
        return jdbc.queryForList("""
                SELECT id FROM invoicing.einvoice WHERE shipment_id = ? AND type = 'ORIGINAL' AND status <> 'VOIDED_DRAFT'
                 ORDER BY created_at, id""", UUID.class, shipment);
    }

    /** The {@code n}-th original drawn up for a shipment, awaited from the listener. */
    private EInvoice.Snapshot original(UUID shipment, int n) {
        Await.until("original " + n + " of shipment " + shipment, ASYNC, () -> originalsOf(shipment).size() == n);
        return queries.get(originalsOf(shipment).get(n - 1));
    }

    private static List<EInvoiceLine> surcharges(EInvoice.Snapshot invoice) {
        return invoice.lines().stream().filter(line -> line.feeKind() == EInvoiceLine.FeeKind.ADDRESS_CHANGE_FEE)
                .toList();
    }

    private long surchargeLinesOfOrder() {
        return jdbc.queryForObject("""
                SELECT count(*) FROM invoicing.einvoice_line l JOIN invoicing.einvoice i ON i.id = l.einvoice_id
                 WHERE i.order_id = ? AND l.fee_kind = 'ADDRESS_CHANGE_FEE'""", Long.class, orderId);
    }

    // ---- scenarios ----------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("1 000 000 before VAT: a fee item of surcharge + VAT; batch 1's original carries one ADDRESS_CHANGE_FEE "
            + "line of 1 000 000 at the rate the change fixed, the day's STANDARD; batch 2's carries none")
    void theFirstOriginalCarriesTheSurchargeWhole() {
        signed(2);
        changeAddress("9 Hai Ba Trung", 1_000_000);
        BigDecimal tax = VatOfTheDay.tax(1_000_000, standard);
        assertThat(feeItems()).singleElement().satisfies(amount ->
                assertThat(amount).isEqualByComparingTo(tax.add(BigDecimal.valueOf(1_000_000))));

        EInvoice.Snapshot first = original(deliverNextBatch(true), 1);
        assertThat(surcharges(first)).singleElement().satisfies(line -> {
            assertThat(line.amount()).isEqualByComparingTo("1000000");
            assertThat(line.taxRate()).isEqualByComparingTo(standard);
            assertThat(line.taxAmount()).isEqualByComparingTo(tax);
            assertThat(line.sku()).isNull();
            assertThat(line.orderLineId()).isNull();
        });
        assertThat(first.warnings()).as("the rate fixed on the change is the day's").isEmpty();

        EInvoice.Snapshot second = original(deliverNextBatch(false), 1);
        assertThat(surcharges(second)).isEmpty();
        assertThat(surchargeLinesOfOrder()).as("carried once").isOne();
    }

    @Test
    @DisplayName("BE-2 review m2: two changes, 15 005 and 1 000 005, one of them fixed at 8 % and one at 10 %, are a "
            + "line each at its own rate: the invoice's surcharge lines with their VAT equal what the fee items "
            + "collect, to the dong; the change fixed at a rate other than the delivery day's is flagged (D34)")
    void twoChangesAreALineEachAndTheInvoiceEqualsWhatWasCollected() {
        signed(1);
        changeAddress("9 Hai Ba Trung", 15_005);
        changeAddress("5 Pasteur", 1_000_005);
        // One change at 8 %, the other at 10 %: the second as if made on a day of the other STANDARD rate - its rate,
        // VAT and fee item as that day would have charged them. Written by hand (the history is append-only) and
        // still as their CHECKs want them.
        BigDecimal eight = new BigDecimal("8");
        BigDecimal other = standard.compareTo(eight) == 0 ? BigDecimal.TEN : eight;
        BigDecimal otherTax = VatOfTheDay.tax(1_000_005, other);
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("""
                    UPDATE ordering.order_address_change SET surcharge_tax_rate = ?, surcharge_tax_amount = ?
                     WHERE order_id = ? AND surcharge = 1000005""", other, otherTax, orderId);
            jdbc.update("""
                    UPDATE payment.installment SET amount = ?
                     WHERE id = (SELECT fee_installment_id FROM ordering.order_address_change
                                  WHERE order_id = ? AND surcharge = 1000005)""",
                    otherTax.add(BigDecimal.valueOf(1_000_005)), orderId);
        });
        BigDecimal collected = feeItems().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(collected).isEqualByComparingTo(BigDecimal.valueOf(15_005 + 1_000_005)
                .add(VatOfTheDay.tax(15_005, standard)).add(otherTax));

        EInvoice.Snapshot invoice = original(deliverNextBatch(true), 1);

        List<EInvoiceLine> lines = surcharges(invoice);
        assertThat(lines).extracting(EInvoiceLine::amount).usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("15005"), new BigDecimal("1000005"));
        assertThat(lines.get(0).taxRate()).isEqualByComparingTo(standard);
        assertThat(lines.get(1).taxRate()).as("the rate fixed on the change").isEqualByComparingTo(other);
        assertThat(lines.stream().map(line -> line.amount().add(line.taxAmount())).reduce(BigDecimal.ZERO,
                BigDecimal::add)).as("the invoice states what the fee items collect").isEqualByComparingTo(collected);
        assertThat(invoice.warnings()).as("the second change's rate is not the delivery day's")
                .contains(EInvoice.Warning.TAX_RATE_DIFFERS_FROM_CONTRACT);
    }

    @Test
    @DisplayName("the original that carried it, issued, then reduced in full for a failed delivery: the next original "
            + "carries it again")
    void aReducedOriginalLeavesTheSurchargeToTheNext() {
        signed(1);
        changeAddress("9 Hai Ba Trung", 1_000_000);
        UUID shipment = deliverNextBatch(true);
        EInvoice.Snapshot wrong = original(shipment, 1);
        assertThat(surcharges(wrong)).hasSize(1);
        assertThat(FirstSend.issue(issuance, queries, wrong.id(), wrong.version(), accountant).status())
                .isEqualTo(EInvoiceStatus.ISSUED);

        // As fulfillment's ShipmentService.correctOutcome: the order follows, and the step is published, together.
        tx.executeWithoutResult(s -> {
            orders.correctShipmentToFailed(orderId, shipment, DeliveryFailureReason.CUSTOMER_ABSENT, null,
                    Instant.now(), staff);
            publisher.publishEvent(new ShipmentStatusChanged(UUID.randomUUID(), shipment, "T-" + shipment, orderId,
                    orders.findById(orderId).orElseThrow().orderNumber(), customer, DemoData.WAREHOUSE_HCM,
                    "DELIVERED", "DELIVERY_FAILED", "CUSTOMER_ABSENT", 1, null, staff, Instant.now()));
        });
        Await.until("the original reduced in full", ASYNC, () -> Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT reversed_at IS NOT NULL FROM invoicing.einvoice WHERE id = ?", Boolean.class, wrong.id())));

        orders.recordShipmentDelivered(orderId, shipment, staff);
        EInvoice.Snapshot next = original(shipment, 2);
        assertThat(surcharges(next)).singleElement()
                .satisfies(line -> assertThat(line.amount()).isEqualByComparingTo("1000000"));
    }

    @Test
    @DisplayName("surcharge 0: no fee item, no line on any invoice, and no fees of the order to invoice")
    void noSurchargeOpensAndInvoicesNothing() {
        signed(1);
        changeAddress("9 Hai Ba Trung", 0);
        assertThat(feeItems()).isEmpty();

        EInvoice.Snapshot invoice = original(deliverNextBatch(true), 1);

        assertThat(surcharges(invoice)).isEmpty();
        assertThat(surchargeLinesOfOrder()).isZero();
        assertThat(shipments.orderFees(orderId, Instant.now())).as("an order with no fee line and no surcharge")
                .isEmpty();
    }
}
