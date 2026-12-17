package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.service.CustomerSalesHistoryService;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.SqlLog;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The customer history card over HTTP (B3.2; THIET-KE k.5; BR-Q27), on the demo customer Trà Sữa Mây
 * (V20261128000200), whose figures are worked out by hand from the seed:
 *
 * <pre>
 *   order  cartons  price  plate fee   net (goods + fee)   signed (days ago)  placed (= signed, 10:00)
 *   O01    40       1,300  1,500,000   53,500,000          125                125
 *   O02    30       1,300  -           39,000,000          112                112
 *   O08    35       1,300  -           45,500,000          103                103
 *   revenue 12 months 138,000,000; 3 orders sold (wf02b's DRAFT order with a DRAFT contract is not one).
 *   overdue: O01's after-delivery installment, total 58,850,000 less the 30 % deposit 17,655,000 = 41,195,000,
 *   due 15 days after the delivery 108 days ago, unpaid (O02, O08 paid in full).
 * </pre>
 *
 * <p>A customer of the test's own carries the failed deliveries and returns, written as the rows the flows leave
 * (session replica, as {@code OrderWorkQueueFilterIntegrationTest} does).</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class CustomerHistoryIntegrationTest {

    private static final UUID TSM = DemoData.demoId("demo:history:customer:TSM");
    private static final String TSM_SKU = "LY-GIAY-DEMO-12OZ-TSM";
    /** Another demo customer's cup: never sold to Trà Sữa Mây. */
    private static final String BMV_SKU = "LY-GIAY-DEMO-12OZ-BMV";
    private static final String HISTORY = "/api/v1/orders/customer-history/";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @Autowired CustomerSalesHistoryService history;

    private SecuredMvc http;
    private UUID tsmSales;

    @BeforeEach
    void signIn() {
        http = new SecuredMvc(mvc, decoder);
        UUID owner = jdbc.queryForObject("SELECT CASE WHEN sales_owner_state = 'ASSIGNED' THEN sales_owner_id END "
                + "FROM customer.customer WHERE id = ?", UUID.class, TSM);
        tsmSales = owner != null ? owner : tx.execute(s -> ReferenceRows.user(entityManager));
    }

    private static LocalDate today() {
        return LocalDate.now(BusinessCalendar.ZONE);
    }

    private static Instant at(int daysAgo, String hhmm) {
        return today().minusDays(daysAgo).atTime(LocalTime.parse(hhmm)).atZone(BusinessCalendar.ZONE).toInstant();
    }

    private static String orderNumber(int signedDaysAgo, int seq) {
        return "SO-" + today().minusDays(signedDaysAgo + 5L).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)
                + "-" + (910000 + seq);
    }

    private JsonNode data(Role role, UUID user, String url) throws Exception {
        String body = http.asRole(role, user, get(url)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
        return json.readTree(body).get("data");
    }

    /** A null field is left out of the JSON (the mapper's NON_NULL inclusion). */
    private static boolean absent(JsonNode node, String field) {
        return !node.has(field) || node.get(field).isNull();
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        collect(node, names);
        return names;
    }

    private static void collect(JsonNode node, List<String> names) {
        if (node.isObject()) {
            for (Iterator<String> it = node.fieldNames(); it.hasNext(); ) {
                String name = it.next();
                names.add(name);
                collect(node.get(name), names);
            }
        } else if (node.isArray()) {
            node.forEach(child -> collect(child, names));
        }
    }

    @Test
    @DisplayName("Sales read Trà Sữa Mây's card: 3 orders sold, 138,000,000 in 12 months, first and latest order, "
            + "41,195,000 overdue, the last price of its cup - and no cost or margin field anywhere in the JSON")
    void salesCardOfTheDemoCustomer() throws Exception {
        JsonNode card = data(Role.SALES_STAFF, tsmSales, HISTORY + TSM + "?skus=" + TSM_SKU + "," + BMV_SKU);

        assertThat(card.get("customerId").asText()).isEqualTo(TSM.toString());
        assertThat(card.get("completedOrders").asLong()).isEqualTo(3);
        assertThat(card.get("revenue12m").decimalValue()).isEqualByComparingTo("138000000");
        assertThat(Instant.parse(card.get("firstOrderAt").asText())).isEqualTo(at(125, "10:00"));
        assertThat(Instant.parse(card.get("latestOrderAt").asText())).isEqualTo(at(103, "10:00"));
        assertThat(card.get("overdueAmount").decimalValue()).isEqualByComparingTo("41195000");
        assertThat(card.get("hasOverdue").asBoolean()).isTrue();
        assertThat(card.get("failedDeliveries").asLong()).isZero();
        assertThat(card.get("returns").asLong()).isZero();
        JsonNode skus = card.get("skus");
        assertThat(skus).hasSize(2);
        assertThat(skus.get(0).get("sku").asText()).isEqualTo(TSM_SKU);
        assertThat(skus.get(0).get("lastSoldUnitPrice").decimalValue()).isEqualByComparingTo("1300");
        assertThat(LocalDate.parse(skus.get(0).get("lastSoldOn").asText())).isEqualTo(today().minusDays(103));
        assertThat(skus.get(0).get("lastOrderNumber").asText()).isEqualTo(orderNumber(103, 8));
        assertThat(skus.get(1).get("sku").asText()).isEqualTo(BMV_SKU);
        assertThat(absent(skus.get(1), "lastSoldUnitPrice")).isTrue();
        assertThat(absent(skus.get(1), "lastOrderNumber")).isTrue();

        assertThat(fieldNames(card)).noneMatch(name -> name.toLowerCase().contains("cost")
                || name.toLowerCase().contains("margin") || name.toLowerCase().contains("floor"));

        // No SKU asked: the ones sold most recently.
        JsonNode recent = data(Role.SALES_STAFF, tsmSales, HISTORY + TSM);
        assertThat(recent.get("skus")).singleElement()
                .satisfies(s -> assertThat(s.get("sku").asText()).isEqualTo(TSM_SKU));
    }

    @Test
    @DisplayName("The margins card for the Sales Manager: each sale of the cup newest first at 1,300, the cost of the "
            + "break in force at the accepted cartons as the quote was sent with it, null before the band was kept")
    void marginsOfTheDemoCustomer() throws Exception {
        UUID manager = tx.execute(s -> ReferenceRows.user(entityManager));
        JsonNode card = data(Role.SALES_MANAGER, manager, HISTORY + TSM + "/margins?skus=" + TSM_SKU);

        JsonNode sales = card.get("skus").get(0).get("sales");
        assertThat(card.get("skus").get(0).get("sku").asText()).isEqualTo(TSM_SKU);
        assertThat(sales).hasSize(3);
        assertThat(sales.get(0).get("orderNumber").asText()).isEqualTo(orderNumber(103, 8));
        assertThat(LocalDate.parse(sales.get(0).get("soldOn").asText())).isEqualTo(today().minusDays(103));
        assertThat(sales.get(1).get("orderNumber").asText()).isEqualTo(orderNumber(112, 2));
        assertThat(sales.get(2).get("orderNumber").asText()).isEqualTo(orderNumber(125, 1));
        sales.forEach(sale -> {
            assertThat(sale.get("unitPrice").decimalValue()).isEqualByComparingTo("1300");
            // The demo quotes were sent before the band was kept.
            assertThat(absent(sale, "costAtTheTime")).isTrue();
            assertThat(absent(sale, "marginOnPrice")).isTrue();
        });

        // O08's quote as if sent with its band: 35 cartons accepted, so the break from 20 (cost 733) is the one in
        // force, not the one from 50 (cost 800). Written and read in one transaction rolled back.
        UUID line = DemoData.demoId("demo:history:quote-line:O08");
        CustomerSalesHistoryService.Margins banded = tx.execute(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            band(line, 20, 733, 843, 1027, "AT_OR_ABOVE_SUGGESTED");
            band(line, 50, 800, 920, 1120, "AT_OR_ABOVE_SUGGESTED");
            // The service itself (the controller asked sales-customer-history-margins:READ), called as the customer's salesperson.
            CustomerSalesHistoryService.Margins found = history.margins(SalesOwners.caller(tsmSales,
                    Role.SALES_STAFF), TSM, List.of(TSM_SKU));
            s.setRollbackOnly();
            return found;
        });
        CustomerSalesHistoryService.Sale o08 = banded.skus().getFirst().sales().getFirst();
        assertThat(o08.orderNumber()).isEqualTo(orderNumber(103, 8));
        assertThat(o08.costAtTheTime()).isEqualByComparingTo("733");
        assertThat(o08.marginOnPrice()).isEqualByComparingTo("43.62");
        assertThat(banded.skus().getFirst().sales().get(1).costAtTheTime()).isNull();
    }

    @Test
    @DisplayName("SOAT-CODE-11 #1: an order amended by a supplement applied is one sale, at the line in force - the "
            + "supplement's price and cost - and the Sales card still counts the order once")
    void anAppliedSupplementIsOneSale() {
        UUID base = DemoData.demoId("demo:history:quote:O08");
        UUID baseLine = DemoData.demoId("demo:history:quote-line:O08");
        UUID supplement = Identifiers.newId();
        UUID line = Identifiers.newId();
        com.stockflow.common.security.CurrentUser sales = SalesOwners.caller(tsmSales, Role.SALES_STAFF);
        Object[] found = tx.execute(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            // The supplement BS1 of O08's quote, applied: CONVERTED into the order it amends, the cup priced again
            // at 1,400 (an ADD line: ck_quote_line_role_shape's before-columns are not this test's subject).
            jdbc.update("""
                    INSERT INTO ordering.quote
                    SELECT (jsonb_populate_record(NULL::ordering.quote, to_jsonb(q) || jsonb_build_object(
                               'id', ?::uuid, 'quote_number', q.quote_number || '-BS1', 'request_id', ?::uuid,
                               'kind', 'SUPPLEMENT', 'base_quote_id', q.id, 'amends_order_id', q.converted_order_id,
                               'supplement_no', 1, 'converted_at', NOW()))).*
                      FROM ordering.quote q WHERE q.id = ?""", supplement, Identifiers.newId(), base);
            jdbc.update("""
                    INSERT INTO ordering.quote_line
                    SELECT (jsonb_populate_record(NULL::ordering.quote_line, to_jsonb(l) || jsonb_build_object(
                               'id', ?::uuid, 'quote_id', ?::uuid, 'line_role', 'ADD',
                               'accepted_unit_price', 1400))).*
                      FROM ordering.quote_line l WHERE l.id = ?""", line, supplement, baseLine);
            // From 20 cartons at 1,400, sent with a cost of 760 (markup 15 / 40: floor 874, suggested 1,064).
            jdbc.update("""
                    INSERT INTO ordering.quote_price_tier (quote_line_id, min_quantity, unit_price, cost_sheet_id,
                        cost_break_cartons, unit_cost, min_markup_percent, target_markup_percent, floor_unit_price,
                        suggested_unit_price, suggested_price_step, band_layer, price_zone, band_snapshot_at)
                    VALUES (?, 20, 1400, ?, 1, 760, 15, 40, 874, 1064, 1, 'DEFAULT', 'AT_OR_ABOVE_SUGGESTED', NOW())""",
                    line, Identifiers.newId());
            Object[] read = {history.margins(sales, TSM, List.of(TSM_SKU)), history.summary(sales, TSM,
                    List.of(TSM_SKU))};
            s.setRollbackOnly();
            return read;
        });
        CustomerSalesHistoryService.Margins margins = (CustomerSalesHistoryService.Margins) found[0];
        List<CustomerSalesHistoryService.Sale> sales08 = margins.skus().getFirst().sales();
        assertThat(sales08).hasSize(3);
        assertThat(sales08).filteredOn(sale -> sale.orderNumber().equals(orderNumber(103, 8))).singleElement()
                .satisfies(sale -> {
                    assertThat(sale.unitPrice()).isEqualByComparingTo("1400");
                    assertThat(sale.costAtTheTime()).isEqualByComparingTo("760");
                    assertThat(sale.marginOnPrice()).isEqualByComparingTo("45.71");
                });
        CustomerSalesHistoryService.Summary summary = (CustomerSalesHistoryService.Summary) found[1];
        assertThat(summary.completedOrders()).isEqualTo(3);
        assertThat(summary.revenue12m()).isEqualByComparingTo("138000000");
    }

    /** The band columns of one break, markup 15 / 40 % at step 1 (the checks hold: floor and suggested worked out). */
    private void band(UUID line, int minQuantity, long cost, long floor, long suggested, String zone) {
        assertThat(jdbc.update("""
                UPDATE ordering.quote_price_tier
                   SET cost_sheet_id = ?, cost_break_cartons = 1, unit_cost = ?, min_markup_percent = 15,
                       target_markup_percent = 40, floor_unit_price = ?, suggested_unit_price = ?,
                       suggested_price_step = 1, band_layer = 'DEFAULT', price_zone = ?, band_snapshot_at = NOW()
                 WHERE quote_line_id = ? AND min_quantity = ?""", Identifiers.newId(), cost, floor, suggested, zone,
                line, minQuantity)).isEqualTo(1);
    }

    @Test
    @DisplayName("Who reads what: Sales Staff never the margins (403); the coordinator neither card (403, unit costs "
            + "are not customer history); the Sales Manager and the Accountant both, for a customer they do not look "
            + "after; a portal customer neither card (403); a salesperson not looking after the customer 409 "
            + "CUSTOMER_OWNED_BY_OTHER_SALES; an unknown customer 404")
    void audiences() throws Exception {
        UUID stranger = new SalesOwners(context).salesperson();
        UUID portal = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID staff = tx.execute(s -> ReferenceRows.user(entityManager));

        http.asRole(Role.SALES_STAFF, tsmSales, get(HISTORY + TSM + "/margins")).andExpect(status().isForbidden());
        http.asRole(Role.PRODUCTION_COORDINATOR, staff, get(HISTORY + TSM + "/margins"))
                .andExpect(status().isForbidden());
        http.asRole(Role.PRODUCTION_COORDINATOR, staff, get(HISTORY + TSM)).andExpect(status().isForbidden());
        for (Role everyCustomer : List.of(Role.SALES_MANAGER, Role.ACCOUNTANT)) {
            http.asRole(everyCustomer, staff, get(HISTORY + TSM + "/margins")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.skus").isArray());
            http.asRole(everyCustomer, staff, get(HISTORY + TSM)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.completedOrders").exists());
        }
        http.asCustomer(portal, get(HISTORY + TSM)).andExpect(status().isForbidden());
        http.asCustomer(portal, get(HISTORY + TSM + "/margins")).andExpect(status().isForbidden());
        if (!stranger.equals(tsmSales) && jdbc.queryForObject("SELECT sales_owner_state = 'ASSIGNED' FROM "
                + "customer.customer WHERE id = ?", Boolean.class, TSM)) {
            http.asRole(Role.SALES_STAFF, stranger, get(HISTORY + TSM)).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("CUSTOMER_OWNED_BY_OTHER_SALES"));
        }
        http.asRole(Role.SALES_STAFF, tsmSales, get(HISTORY + Identifiers.newId())).andExpect(status().isNotFound());
        http.asRole(Role.SALES_STAFF, tsmSales, get(HISTORY + TSM).param("skus", "not a sku!"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("Failed deliveries count every case of the customer's orders; returns those not rejected, cancelled "
            + "or expired; an order without a signed contract is not sold")
    void failedDeliveriesAndReturns() throws Exception {
        UUID customer = Identifiers.newId();
        UUID login = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID order = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO customer.customer (id, user_id, full_name, email, status, version, created_at)
                    VALUES (?, ?, 'History customer', ?, 'ACTIVE', 0, NOW())""", customer, login,
                    "history-" + customer + "@example.com");
            jdbc.update("""
                    INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount,
                        currency, placed_at, created_at, contract_signed_at)
                    VALUES (?, ?, ?, ?, 'CONFIRMED', 0, 'VND', NOW(), NOW(), NOW())""", order,
                    "SO-%s%s%011d".formatted(today().format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE),
                            ReferenceRows.ORDER_NUMBER_INFIX,
                            Long.remainderUnsigned(order.getLeastSignificantBits(), 100_000_000_000L)),
                    customer, Identifiers.newId());
        });
        failureCase(order, "OPEN");
        failureCase(order, "CANCELLED");
        for (String state : List.of("REQUESTED", "AWAITING_RETURN", "REJECTED", "CANCELLED", "EXPIRED")) {
            returnRequest(order, state);
        }

        JsonNode card = data(Role.SALES_STAFF, tsmSales, HISTORY + customer);

        assertThat(card.get("failedDeliveries").asLong()).isEqualTo(2);
        assertThat(card.get("returns").asLong()).isEqualTo(2);
        assertThat(card.get("completedOrders").asLong()).isZero();
        assertThat(card.get("revenue12m").decimalValue()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(absent(card, "firstOrderAt")).isTrue();
        assertThat(card.get("hasOverdue").asBoolean()).isFalse();
        assertThat(card.get("skus")).isEmpty();
    }

    private void failureCase(UUID orderId, String state) {
        boolean closed = !"OPEN".equals(state);
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("""
                    INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, receipt_id, receipt_number,
                        warehouse_id, failure_reason, status, opened_at, goods_back_at, decided_by, decided_at,
                        decision_note, closed_at, closed_by)
                    VALUES (?, ?, ?, ?, ?, ?, 'REFUSED', ?, NOW(), NOW(), ?, ?, ?, ?, ?)""", Identifiers.newId(),
                    orderId, Identifiers.newId(), Identifiers.newId(), "RR-HIS-" + UUID.randomUUID().toString()
                            .substring(24).toUpperCase(), DemoData.WAREHOUSE_HCM, state, closed ? tsmSales : null,
                    closed ? Timestamp.from(Instant.now()) : null, closed ? "Khach khong nhan nua" : null,
                    closed ? Timestamp.from(Instant.now()) : null, closed ? tsmSales : null);
        });
    }

    private void returnRequest(UUID orderId, String state) {
        UUID id = Identifiers.newId();
        boolean decided = List.of("AWAITING_RETURN", "REJECTED", "EXPIRED").contains(state);
        // ck_return_request_cancelled: cancelled (by the customer, before a decision) with who and why.
        boolean cancelled = "CANCELLED".equals(state);
        // ck_return_request_closed: closed exactly when it ended.
        boolean closed = List.of("RESOLVED", "REJECTED", "CANCELLED", "EXPIRED").contains(state);
        // ck_return_request_goods_required: a return whose goods come back (or came back) requires them.
        boolean goodsBack = List.of("AWAITING_RETURN", "RECEIVED", "SETTLEMENT_PENDING", "RESOLVED", "EXPIRED")
                .contains(state);
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("""
                    INSERT INTO ordering.return_request (id, rma_number, order_id, customer_id, status, reason_code,
                        requested_at, order_number, request_id, channel, requested_by, return_required,
                        return_deadline, decided_by, decided_at, rejection_reason, closed_at, cancelled_by,
                        cancellation_reason)
                    SELECT ?, ?, o.id, o.customer_id, ?, 'PRINT_DEFECT', NOW(), o.order_number, ?, 'PORTAL', ?,
                           ?, ?, ?, ?, ?, ?, ?, ?
                      FROM ordering.customer_order o WHERE o.id = ?""", id,
                    "RMA-HIS-" + id.toString().substring(24).toUpperCase(), state, UUID.randomUUID(), tsmSales,
                    goodsBack ? Boolean.TRUE : ("REJECTED".equals(state) ? Boolean.FALSE : null),
                    goodsBack ? Timestamp.from(Instant.now().plusSeconds(14 * 86_400L)) : null,
                    decided ? tsmSales : null,
                    decided ? Timestamp.from(Instant.now()) : null, "REJECTED".equals(state) ? "Loi do van chuyen" : null,
                    closed ? Timestamp.from(Instant.now()) : null, cancelled ? tsmSales : null,
                    cancelled ? "Khach doi y" : null, orderId);
        });
    }

    @Test
    @DisplayName("A fixed number of statements: one SKU or three, the card reads the same count")
    void statementCountIsFixed() {
        com.stockflow.common.security.CurrentUser manager = SalesOwners.caller(tsmSales, Role.SALES_STAFF);
        history.summary(manager, TSM, List.of(TSM_SKU));   // warm-up: caches, first-use lookups
        List<String> one = SqlLog.during(() -> history.summary(manager, TSM, List.of(TSM_SKU)));
        List<String> three = SqlLog.during(() -> history.summary(manager, TSM, List.of(TSM_SKU, BMV_SKU,
                "LY-GIAY-DEMO-12OZ-CPS")));
        List<String> none = SqlLog.during(() -> history.summary(manager, TSM, null));
        assertThat(three).hasSameSizeAs(one);
        assertThat(none).hasSameSizeAs(one);
        // Measured: the customer and its addresses (CustomerService.findById), its owner (scope), this module's one
        // statement of figures, the last prices (CustomerSalesHistory.lastSold), payment's two of the credit position.
        assertThat(one).hasSize(7);

        List<String> marginsOne = SqlLog.during(() -> history.margins(manager, TSM, List.of(TSM_SKU)));
        List<String> marginsThree = SqlLog.during(() -> history.margins(manager, TSM, List.of(TSM_SKU, BMV_SKU,
                "LY-GIAY-DEMO-12OZ-CPS")));
        assertThat(marginsThree).hasSameSizeAs(marginsOne);
        // The customer and its addresses, its owner, and the one statement of sales.
        assertThat(marginsOne).hasSize(4);
    }
}
