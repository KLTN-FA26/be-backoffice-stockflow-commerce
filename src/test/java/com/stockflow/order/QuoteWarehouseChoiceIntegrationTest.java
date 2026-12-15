package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.IncomingFiles;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.service.QuoteWarehouseAvailability;
import com.stockflow.order.internal.service.QuotedShippingWarehouse;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.order.internal.service.ShippingWarehouseService;
import com.stockflow.payment.internal.domain.PaymentReceipt;
import com.stockflow.payment.internal.service.PaymentReceiptService;
import com.stockflow.support.Await;
import com.stockflow.support.CartonRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TestPdfs;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Owner decision 2026-12-06 on the real database, through the services the controllers call: the order of a quote
 * ships from the quote's "Kho dự kiến xuất". Once the order is CONFIRMED the system chooses that warehouse itself, in the
 * name of whoever drew the quote up, and holds there exactly as Sales' choice would - even when another warehouse has
 * more; Sales may change it while nothing ties the order to it, and the chooser names the warehouse the fee was priced
 * from. While Sales draw the quote up, each warehouse's cartons and room are shown with the order's own figures.
 *
 * <p>Annotated as {@link Wf02SalesFlowIntegrationTest} is, so the two share one application context. The quote goes
 * the real way - drafted, priced, sent from the demo HCM warehouse ({@code SendableQuotes}), accepted, converted -
 * and the order is confirmed by its receipt; the credit-held route is {@code Wf02SalesFlowIntegrationTest}'s DS-02b.</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.provider=smtp", "stockflow.notification.email.customer.enabled=false"})
class QuoteWarehouseChoiceIntegrationTest {

    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final Duration ASYNC = Duration.ofSeconds(15);
    /** A bin of the demo history's Đồng Nai warehouse (V20261128000200): the warehouse the quote does not name. */
    private static final String DNI_BIN = "DNI-A01-1-A";

    @Autowired Quotes quotes;
    @Autowired com.stockflow.order.internal.service.QuoteShippingFeeEstimateService freightBudgets;
    @Autowired com.stockflow.customer.api.CustomerService freightCustomers;
    @Autowired SalesContracts contracts;
    @Autowired OrderService orders;
    @Autowired PaymentReceiptService receipts;
    @Autowired CustomerService customers;
    @Autowired ShippingWarehouseService shippingWarehouses;
    @Autowired QuotedShippingWarehouse quotedWarehouse;
    @Autowired QuoteWarehouseAvailability availability;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @MockitoBean JavaMailSenderImpl mail;

    private CurrentUser sales;
    private CurrentUser portal;
    private UUID accountant;
    private UUID customerId;
    private LocalDate today;

    @BeforeEach
    void setUp() {
        UUID salesUser = tx.execute(s -> ReferenceRows.user(entityManager));
        sales = new CurrentUser(salesUser, "sales-" + salesUser, Set.of(Role.SALES_STAFF), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        portal = new CurrentUser(portalUser, "portal-" + portalUser, Set.of(Role.CUSTOMER), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        accountant = tx.execute(s -> ReferenceRows.user(entityManager));
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                    VALUES (?, ?, 'Cong ty kho bao gia', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                    customerId, portalUser, "qwh-" + customerId + "@example.com");
            jdbc.update("""
                    INSERT INTO customer.customer_legal_profile (id, customer_id, registered_address,
                        representative_name, representative_title, version, created_at)
                    VALUES (?, ?, '12 Nguyen Hue, TP HCM', 'Le Van D', 'Director', 0, NOW())""",
                    Identifiers.newId(), customerId);
        });
        customers.addAddress(customerId, salesUser, true, new SaveAddressCommand("SHIPPING", "Nguyen Van A",
                "0901234567", "1 Le Loi", null, "26734", "Ben Nghe", "79", "Ho Chi Minh", "VN", null, true, null));
        today = LocalDate.now(VIETNAM);
    }

    // ---- fixtures ---------------------------------------------------------------------------------------------------

    private <T> T asSales(Supplier<T> call) {
        return WithCurrentUser.call(sales, DataScope.ALL, call);
    }

    /** A first production of a STANDARD product, 10 pieces a carton, of the customer. */
    private String sku() {
        return CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10, "STANDARD", false).sku();
    }

    /** {@code cartons} cartons of 10 of {@code sku} in a bin of the Đồng Nai warehouse. */
    private void stockAtDongNai(String sku, int cartons) {
        tx.executeWithoutResult(s -> CartonRows.stock(jdbc, sku, DNI_BIN, cartons, 10, null,
                Instant.now().minus(Duration.ofDays(2))));
    }

    private Quotes.Draft draft(String sku, int cartons, List<Quotes.Fee> fees) {
        return new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, List.of(new Quotes.Line(sku, cartons,
                List.of(new Quotes.Tier(2, new BigDecimal("3000"))))), null, fees, 1, "79", "Thành phố Hồ Chí Minh");
    }

    /** Drafted, its plate fee priced, sent from the demo HCM warehouse, accepted as offered: the ACCEPTED quote. */
    private Quotes.QuoteView accepted(String sku, int cartons) {
        Quotes.QuoteView drafted = quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc,
                UUID.randomUUID(), customerId, draft(sku, cartons, List.of())));
        Quotes.QuoteView priced = quotes.edit(sales, drafted.id(), drafted.version(), draft(sku, cartons, List.of(
                new Quotes.Fee(FeeKind.PLATE_FEE, sku, new BigDecimal("500000")))));
        Quotes.QuoteView sent = new com.stockflow.support.SendableQuotes(quotes, freightBudgets, freightCustomers, jdbc, tx, entityManager)
                .send(sales, drafted.id(), priced.version());
        assertThat(sent.originWarehouseId()).isEqualTo(DemoData.WAREHOUSE_HCM);
        Quotes.QuoteView seen = quotes.get(portal, sent.id());
        return quotes.accept(portal, sent.id(), new Quotes.Acceptance(seen.version(),
                Map.of(seen.lines().getFirst().id(), cartons)));
    }

    private UUID converted(Quotes.QuoteView accepted) {
        return quotes.convert(sales, accepted.id(), new Quotes.Conversion(accepted.version(), null, null))
                .convertedOrder().orderId();
    }

    /** Its contract - one batch three weeks out, all paid on signing - sent, signed and paid: CONFIRMED by itself. */
    private void confirmed(UUID orderId) {
        UUID line = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ?", UUID.class, orderId);
        int cartons = jdbc.queryForObject("SELECT cartons FROM ordering.order_line WHERE order_id = ?", Integer.class,
                orderId);
        SalesContracts.ContractView drafted = asSales(() -> contracts.create(sales, orderId, new SalesContracts.Draft(
                null, List.of(new SalesContracts.Batch(today.plusDays(21), today.plusDays(23),
                List.of(new SalesContracts.BatchLine(line, cartons)))), List.of(new SalesContracts.Installment(
                "Thanh toan khi ky", "ON_SIGNING", null, new BigDecimal("100"), 0, null)))));
        SalesContracts.ContractView sent = asSales(() -> contracts.send(sales, orderId, drafted.version()));
        byte[] scan = TestPdfs.blank();
        asSales(() -> contracts.sign(sales, orderId, sent.version(), IncomingFiles.sent(List.of(
                new FileUpload("signed.pdf", "application/pdf", scan.length, new ByteArrayInputStream(scan)))), today));
        assertThat(status(orderId)).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(warehouseOf(orderId)).as("no warehouse before it is confirmed").isNull();
        Map<String, Object> due = jdbc.queryForMap("SELECT id, amount FROM payment.installment WHERE order_id = ? "
                + "AND milestone = 'ON_SIGNING'", orderId);
        receipts.record(new PaymentReceiptService.RecordReceiptCommand(customerId,
                "FT" + UUID.randomUUID().toString().replace("-", "").substring(0, 14).toUpperCase(), today, null,
                List.of(new PaymentReceipt.Payment((UUID) due.get("id"), (BigDecimal) due.get("amount"))),
                accountant));
        Await.until("the order confirmed by its receipt", ASYNC, () -> status(orderId) == OrderStatus.CONFIRMED);
    }

    /** Waits until the confirmation's listener - the choice, then the notice - has run for the order. */
    private void listenerDone(UUID orderId) {
        Await.until("the confirmation's listener done", ASYNC, () -> jdbc.queryForObject("""
                SELECT count(*) FROM event_publication
                 WHERE listener_id LIKE '%OrderConfirmedNotices%' AND serialized_event LIKE ?
                   AND completion_date IS NOT NULL""", Integer.class, "%" + orderId + "%") > 0);
    }

    private OrderStatus status(UUID orderId) {
        return orders.findById(orderId).orElseThrow().status();
    }

    private UUID warehouseOf(UUID orderId) {
        return jdbc.queryForObject("SELECT shipping_warehouse_id FROM ordering.customer_order WHERE id = ?",
                UUID.class, orderId);
    }

    private long reservations(UUID orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM inventory.stock_reservation WHERE order_id = ? AND status = "
                + "'HELD'", Long.class, orderId);
    }

    private long confirmedNotices(UUID orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE dedupe_key = ?",
                Long.class, "confirmed:" + orderId);
    }

    private UUID quoteOf(UUID orderId) {
        return jdbc.queryForObject("SELECT id FROM ordering.quote WHERE converted_order_id = ? AND kind = 'STANDARD'",
                UUID.class, orderId);
    }

    /** An option as the figures it shows, line ids left out (an order's lines are not its quote's). */
    private static List<String> figures(List<ShippingWarehouseService.Option> options) {
        return options.stream().map(o -> String.join("|", o.warehouseCode(), String.valueOf(o.holdsEveryLine()),
                String.valueOf(o.availableCartons()), String.valueOf(o.projectedFreeM3()), String.valueOf(o.pendingM3()),
                String.valueOf(o.freeIfAllApprovedM3()), String.valueOf(o.neededM3()),
                String.valueOf(o.exceedsProjected()), String.valueOf(o.exceedsIfAllApproved()),
                o.lines().stream().map(l -> l.sku() + ":" + l.cartons() + ":" + l.availableCartons()).toList()
                        .toString())).toList();
    }

    // ---- scenarios --------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("confirmed: the system chooses the quote's warehouse in the name of who drew the quote up, holds its "
            + "cartons there, and Sales are not told to choose; a replay chooses and holds nothing more")
    void confirmedChoosesTheQuotesWarehouse() {
        String sku = sku();
        CustomerSkuRows.stock(jdbc, tx, sku, 60);   // 6 cartons of 10 at HCM
        UUID orderId = converted(accepted(sku, 4));
        confirmed(orderId);

        Await.until("the quote's warehouse chosen", ASYNC, () -> warehouseOf(orderId) != null);
        assertThat(warehouseOf(orderId)).isEqualTo(DemoData.WAREHOUSE_HCM);
        UUID quoteId = quoteOf(orderId);
        UUID expectedBy = jdbc.queryForObject("SELECT COALESCE(sales_owner_id, ?) FROM ordering.quote WHERE id = ?",
                UUID.class, sales.userId(), quoteId);
        assertThat(jdbc.queryForObject("SELECT shipping_warehouse_chosen_by FROM ordering.customer_order WHERE id = ?",
                UUID.class, orderId)).as("the quote's salesperson, else who drew it up").isEqualTo(expectedBy);
        ShippingWarehouseService.Coverage coverage = shippingWarehouses.coverage(orderId);
        assertThat(coverage.fullyHeld()).as("held there as a choice by hand holds").isTrue();
        assertThat(coverage.batches()).singleElement().satisfies(batch -> assertThat(batch.fullyHeld()).isTrue());
        long held = reservations(orderId);
        assertThat(held).isPositive();
        listenerDone(orderId);
        assertThat(confirmedNotices(orderId)).as("placed by the system: nobody is told to choose").isZero();

        assertThat(quotedWarehouse.chooseForConfirmed(orderId)).as("a redelivered event").isFalse();
        assertThat(shippingWarehouses.chooseFirst(orderId, DemoData.WAREHOUSE_HCM, sales.userId())).isEmpty();
        assertThat(reservations(orderId)).as("nothing held twice").isEqualTo(held);
        assertThat(quotedWarehouse.quotedWarehouseOf(orderId)).get()
                .extracting(w -> w.id(), w -> w.code()).containsExactly(DemoData.WAREHOUSE_HCM, "HCM");
    }

    @Test
    @DisplayName("the quote's warehouse is kept though another holds every carton: nothing held, the batch short for "
            + "production; Sales may still change it while nothing is held, and a replay keeps their choice")
    void theQuotesWarehouseIsKeptThenSalesChangeIt() {
        String sku = sku();
        stockAtDongNai(sku, 6);
        UUID orderId = converted(accepted(sku, 4));
        confirmed(orderId);

        Await.until("the quote's warehouse chosen", ASYNC, () -> warehouseOf(orderId) != null);
        assertThat(warehouseOf(orderId)).as("the fee's route, not the fuller warehouse")
                .isEqualTo(DemoData.WAREHOUSE_HCM);
        assertThat(reservations(orderId)).as("nothing of it at HCM").isZero();
        assertThat(shippingWarehouses.coverage(orderId).batches()).singleElement()
                .satisfies(batch -> assertThat(batch.lines()).singleElement()
                        .satisfies(line -> assertThat(line.shortCartons()).isEqualTo(4)));
        ShippingWarehouseService.Options options = shippingWarehouses.options(orderId);
        assertThat(options.chosenWarehouseId()).isEqualTo(DemoData.WAREHOUSE_HCM);
        assertThat(options.changeLock()).as("nothing held, nothing sent: Sales may change it")
                .isEqualTo(ShippingWarehouseService.ChangeLock.NONE);
        assertThat(options.warehouses().getFirst().warehouseCode()).as("Đồng Nai holds every line: ranked first")
                .isEqualTo("DNI");

        UUID dongNai = options.warehouses().getFirst().warehouseId();
        ShippingWarehouseService.Coverage moved = shippingWarehouses.choose(orderId, dongNai, sales.userId());
        assertThat(moved.fullyHeld()).isTrue();
        assertThat(warehouseOf(orderId)).isEqualTo(dongNai);
        assertThat(quotedWarehouse.chooseForConfirmed(orderId)).as("a replay never undoes Sales' choice").isFalse();
        assertThat(warehouseOf(orderId)).isEqualTo(dongNai);
        assertThat(quotedWarehouse.quotedWarehouseOf(orderId)).as("the fee stays priced from the quote's")
                .get().extracting(w -> w.id()).isEqualTo(DemoData.WAREHOUSE_HCM);
        assertThatThrownBy(() -> shippingWarehouses.choose(orderId, DemoData.WAREHOUSE_HCM, sales.userId()))
                .as("held now: BR-22").isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.ORDER_SHIPPING_WAREHOUSE_LOCKED));
    }

    @Test
    @DisplayName("the quote's hint has the order's own figures: the quote's lines, and a draft's lines, give what the "
            + "order's options give while nothing is held for it")
    void theQuoteHintIsTheOrdersOptions() {
        String sku = sku();
        stockAtDongNai(sku, 3);
        Quotes.QuoteView accepted = accepted(sku, 4);

        QuoteWarehouseAvailability.Availability ofQuote = availability.ofQuote(accepted.id());
        assertThat(ofQuote.quoteId()).isEqualTo(accepted.id());
        assertThat(ofQuote.originWarehouse().warehouseId()).isEqualTo(DemoData.WAREHOUSE_HCM);
        assertThat(ofQuote.originWarehouse().warehouseCode()).isEqualTo("HCM");
        ShippingWarehouseService.Option dni = ofQuote.warehouses().stream()
                .filter(o -> o.warehouseCode().equals("DNI")).findFirst().orElseThrow();
        assertThat(dni.lines()).singleElement().satisfies(line -> {
            assertThat(line.cartons()).isEqualTo(4);
            assertThat(line.availableCartons()).isEqualTo(3);
        });
        assertThat(dni.holdsEveryLine()).isFalse();

        UUID orderId = converted(accepted);
        confirmed(orderId);
        Await.until("the quote's warehouse chosen", ASYNC, () -> warehouseOf(orderId) != null);
        assertThat(reservations(orderId)).as("nothing at HCM: the order holds nothing").isZero();

        List<String> order = figures(shippingWarehouses.options(orderId).warehouses());
        assertThat(figures(availability.ofQuote(accepted.id()).warehouses())).isEqualTo(order);
        assertThat(figures(availability.ofLines(List.of(new QuoteWarehouseAvailability.Line(sku, 4))).warehouses()))
                .isEqualTo(order);
    }

    @Test
    @DisplayName("a draft's SKU without a carton unit is refused as saving the draft would be")
    void aDraftLineWithoutACartonUnit() {
        assertThatThrownBy(() -> availability.ofLines(List.of(new QuoteWarehouseAvailability.Line(
                "NO-SUCH-SKU-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(), 2))))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.CARTON_SPEC_MISSING));
    }
}
