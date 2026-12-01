package com.stockflow.order;

import com.jayway.jsonpath.JsonPath;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.ThreadStatements;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Audit bo-17 over HTTP: every row of the back-office order list carries {@code paidAmount}, {@code outstandingAmount}
 * and {@code overdueAmount}, read for the whole page in one batch - not one read of the installments per row.
 *
 * <p>One customer, three orders: one paid in full on signing, one signed and paid in part whose installment on signing
 * is past its due day, one DRAFT with no contract. The past due day is the installment's due day moved back, as time
 * passing would leave it ({@code OverdueInstallmentNoticeIntegrationTest} moves it the same way).</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000", ThreadStatements.PROPERTY})
class OrderListPaymentAmountsIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private UUID staff;
    private UUID customer;
    private UUID paid;
    private UUID overdue;
    private UUID draft;
    private BigDecimal overdueOwed;

    @BeforeEach
    void threeOrders() {
        ConfirmedOrders orders = new ConfirmedOrders(context);
        staff = tx.execute(s -> ReferenceRows.user(entityManager));
        customer = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, full_name, email, status, version, created_at)
                VALUES (?, 'Cong ty Tien Hang', ?, 'ACTIVE', 0, NOW())""", customer,
                "money-" + customer + "@example.com"));
        var sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50);

        paid = orders.confirmed(customer, ConfirmedOrders.Line.cartons(sku, 10, 40_000)).orderId();

        var signed = orders.signed(customer, ConfirmedOrders.Line.cartons(sku, 4, 40_000));
        overdue = signed.orderId();
        UUID onSigning = signed.seq(1);
        orders.pay(customer, onSigning, new BigDecimal("1000000"));
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE payment.installment SET due_date = due_date - 10 WHERE id = ?", onSigning);
        });
        overdueOwed = jdbc.queryForObject("SELECT amount - paid_amount - reduced_amount FROM payment.installment "
                + "WHERE id = ?", BigDecimal.class, onSigning);

        draft = orders.draft(customer, List.of(ConfirmedOrders.Line.cartons(sku, 2, 40_000)));
    }

    private SecuredMvc http() {
        return new SecuredMvc(mvc, decoder);
    }

    private Map<String, Map<String, Object>> rows(Role role, int size) throws Exception {
        String body = http().asRole(role, staff, get("/api/v1/orders").param("customerId", customer.toString())
                        .param("size", String.valueOf(size)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        List<Map<String, Object>> items = JsonPath.read(body, "$.data.items");
        Map<String, Map<String, Object>> byId = new java.util.HashMap<>();
        items.forEach(row -> byId.put((String) row.get("orderId"), row));
        return byId;
    }

    private BigDecimal installmentsTotal(UUID orderId) {
        return jdbc.queryForObject("SELECT SUM(amount) FROM payment.installment WHERE order_id = ?", BigDecimal.class,
                orderId);
    }

    private static BigDecimal money(Map<String, Object> row, String field) {
        Object value = row.get(field);
        return value == null ? null : new BigDecimal(value.toString());
    }

    @Test
    @DisplayName("a page of paid, overdue and no-contract orders: each row carries its paid, outstanding and overdue "
            + "amounts; the order without a contract has nulls")
    void amountsPerRow() throws Exception {
        var rows = rows(Role.SALES_MANAGER, 10);
        assertThat(rows).containsKeys(paid.toString(), overdue.toString(), draft.toString());

        var paidRow = rows.get(paid.toString());
        assertThat(money(paidRow, "paidAmount")).isEqualByComparingTo(installmentsTotal(paid));
        assertThat(money(paidRow, "outstandingAmount")).isEqualByComparingTo("0");
        assertThat(money(paidRow, "overdueAmount")).isEqualByComparingTo("0");

        var overdueRow = rows.get(overdue.toString());
        assertThat(money(overdueRow, "paidAmount")).isEqualByComparingTo("1000000");
        assertThat(money(overdueRow, "outstandingAmount"))
                .isEqualByComparingTo(installmentsTotal(overdue).subtract(new BigDecimal("1000000")));
        assertThat(money(overdueRow, "overdueAmount")).as("what the late installment still owes")
                .isEqualByComparingTo(overdueOwed).isPositive();

        var draftRow = rows.get(draft.toString());
        assertThat(List.of("paidAmount", "outstandingAmount", "overdueAmount")).allSatisfy(field ->
                assertThat(draftRow.get(field)).as(field + ": no contract, no figures").isNull());
    }

    @Test
    @DisplayName("the figures agree with GET /installments/orders/{orderId}")
    void agreesWithTheInstallmentsScreen() throws Exception {
        String body = http().asRole(Role.SALES_MANAGER, staff, get("/api/v1/installments/orders/" + overdue))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var row = rows(Role.SALES_MANAGER, 10).get(overdue.toString());
        assertThat(money(row, "paidAmount"))
                .isEqualByComparingTo(new BigDecimal(JsonPath.read(body, "$.data.paid").toString()));
        assertThat(money(row, "outstandingAmount"))
                .isEqualByComparingTo(new BigDecimal(JsonPath.read(body, "$.data.outstanding").toString()));
    }

    @Test
    @DisplayName("a reader of orders who does not read installments gets no money figures")
    void notForWhoDoesNotReadInstallments() throws Exception {
        var rows = rows(Role.PRODUCTION_COORDINATOR, 10);
        assertThat(rows).containsKey(overdue.toString());
        assertThat(List.of("paidAmount", "outstandingAmount", "overdueAmount")).allSatisfy(field ->
                assertThat(rows.get(overdue.toString()).get(field)).as(field).isNull());
    }

    @Test
    @DisplayName("00 §2.1: a reader of orders who does not read installments reads goods and dates, not what the order "
            + "is worth - on the list and the detail; Sales still read it")
    void noOrderMoneyForWhoDoesNotReadInstallments() throws Exception {
        var row = rows(Role.PRODUCTION_COORDINATOR, 10).get(overdue.toString());
        assertThat(List.of("totalAmount", "netAmount", "taxAmount", "effectiveTotal")).allSatisfy(field ->
                assertThat(row.get(field)).as(field).isNull());

        String detail = http().asRole(Role.PRODUCTION_COORDINATOR, staff, get("/api/v1/orders/" + overdue))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        Map<String, Object> order = JsonPath.read(detail, "$.data");
        assertThat(order).as("null fields are left out of the JSON")
                .doesNotContainKeys("totalAmount", "netAmount", "taxAmount", "fees", "settlementReadiness")
                .containsKeys("orderNumber", "status", "lines");
        List<Map<String, Object>> lines = JsonPath.read(detail, "$.data.lines");
        assertThat(lines).isNotEmpty().allSatisfy(line -> {
            assertThat(line.get("unitPrice")).as("unitPrice").isNull();
            assertThat(line.get("lineTotal")).as("lineTotal").isNull();
            assertThat(line.get("taxAmount")).as("taxAmount").isNull();
            assertThat(line.get("sku")).as("the goods stay").isNotNull();
            assertThat(line.get("cartons")).as("the goods stay").isNotNull();
        });

        String sales = http().asRole(Role.SALES_MANAGER, staff, get("/api/v1/orders/" + overdue))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(new BigDecimal(JsonPath.read(sales, "$.data.totalAmount").toString())).isPositive();
        assertThat(new BigDecimal(JsonPath.read(sales, "$.data.lines[0].unitPrice").toString())).isPositive();
    }

    @Test
    @DisplayName("the figures cost one statement per page: a page of three costs what a page of one does, and one "
            + "more than the same page without them")
    void oneStatementPerPage() throws Exception {
        // Measured as the cost the money figures ADD to the same page: on CI the shared database holds orders of
        // other tests, and what the rest of the list costs per row is not this test's subject.
        long addedToOne = statements(Role.SALES_MANAGER, 1) - statements(Role.PRODUCTION_COORDINATOR, 1);
        long addedToThree = statements(Role.SALES_MANAGER, 3) - statements(Role.PRODUCTION_COORDINATOR, 3);
        assertThat(addedToThree).as("one batched read of the page's installments").isEqualTo(1);
        assertThat(addedToThree).as("not one read per row").isEqualTo(addedToOne);
    }

    /**
     * Statements the list prepares for a page of {@code size}, counted on the request's own thread
     * ({@link ThreadStatements}): the SessionFactory's statistics also counted the application's work on other threads
     * - the assistant's knowledge index after a snapshot sync, listeners after commit - and "the least of a few runs"
     * did not take it out on CI (a page of one measured four statements more than a page of three).
     */
    private long statements(Role role, int size) throws Exception {
        rows(role, size);
        ThreadStatements.reset();
        rows(role, size);
        return ThreadStatements.count();
    }
}
