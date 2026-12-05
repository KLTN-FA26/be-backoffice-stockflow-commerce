package com.stockflow.reporting;

import com.jayway.jsonpath.JsonPath;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveCreditTermsCommand;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.payment.api.CustomerReceivable;
import com.stockflow.payment.api.FinanceFigures;
import com.stockflow.payment.api.FinanceFigures.InstallmentSet;
import com.stockflow.payment.api.Receivables;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.SecuredMvc;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The finance screens' figures (owner decision 2026-12-05, "Duyệt màn tài chính") on a contract signed through the real
 * flow and then moved to known ages: each figure of one customer is exactly what its installments still owe, the rows a
 * figure opens add up to it, the aging agrees with the receivables report, and only the accountant and the
 * administrator read any of it.
 *
 * <p>The contract: 30% on signing (made 3 days overdue), 20% before delivery (its milestone came: it blocks the
 * handover), 50% after delivery (delivered, due 45 days ago: receivable, 31-60 days overdue).</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class FinanceReportIntegrationTest {

    private static final List<SalesContracts.Installment> PLAN = List.of(
            new SalesContracts.Installment("Dat coc", "ON_SIGNING", null, new BigDecimal("30"), 0, null),
            new SalesContracts.Installment("Truoc giao", "BEFORE_DELIVERY", null, new BigDecimal("20"), null, null),
            new SalesContracts.Installment("Sau giao", "AFTER_DELIVERY", null, new BigDecimal("50"), 30, null));

    @Autowired MockMvc mockMvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired CustomerService customers;
    @Autowired FinanceFigures figures;
    @Autowired Receivables receivables;

    private SecuredMvc mvc;
    private ConfirmedOrders orders;
    private UUID accountant;
    private UUID customer;
    private UUID contractId;
    private ConfirmedOrders.Signed signed;
    private LocalDate today;
    private BigDecimal onSigning;
    private BigDecimal beforeDelivery;
    private BigDecimal afterDelivery;

    @BeforeEach
    void aContractAtKnownAges() {
        mvc = new SecuredMvc(mockMvc, decoder);
        orders = new ConfirmedOrders(context);
        today = LocalDate.now(ConfirmedOrders.VIETNAM);
        accountant = staff("ACCOUNTANT");
        customer = Identifiers.newId();
        String taxCode = "03" + (10_000_000 + ThreadLocalRandom.current().nextInt(89_999_999));
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, full_name, email, tax_code, status, version, created_at)
                VALUES (?, 'Công ty TNHH Lẩu Thái Phố', ?, ?, 'ACTIVE', 0, NOW())""", customer,
                "finance-" + customer + "@example.com", taxCode));
        customers.saveCreditTerms(new SaveCreditTermsCommand(customer, new BigDecimal("1000000000"), 30,
                "ample credit", accountant, null));
        var sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50);
        signed = orders.signed(customer, PLAN, ConfirmedOrders.Line.cartons(sku, 10, 40_000));
        // Ages no flow could reach today: the milestones' days are moved back with the installment triggers off for
        // this one transaction (a milestone that came does not change - tg_installment_transition).
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE payment.installment SET due_date = ? WHERE id = ?", today.minusDays(3), signed.seq(1));
            jdbc.update("UPDATE payment.installment SET reached_at = NOW(), status = 'DUE' WHERE id = ?",
                    signed.seq(2));
            jdbc.update("UPDATE payment.installment SET reached_at = NOW(), due_date = ?, status = 'DUE' WHERE id = ?",
                    today.minusDays(45), signed.seq(3));
        });
        onSigning = amount(signed.seq(1));
        beforeDelivery = amount(signed.seq(2));
        afterDelivery = amount(signed.seq(3));
        contractId = jdbc.queryForObject("SELECT contract_id FROM payment.installment WHERE id = ?", UUID.class,
                signed.seq(1));
    }

    private BigDecimal amount(UUID installment) {
        return jdbc.queryForObject("SELECT amount FROM payment.installment WHERE id = ?", BigDecimal.class,
                installment);
    }

    private UUID staff(String role) {
        UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO identity.user_role (id, user_id, role_id, version, created_at)
                SELECT gen_random_uuid(), ?, id, 0, NOW() FROM identity.app_role WHERE code = ?""", user, role));
        return user;
    }

    private FinanceFigures.ItemTotals totals(InstallmentSet set) {
        return figures.totals(set, today, customer);
    }

    private static void is(FinanceFigures.ItemTotals totals, BigDecimal amount, long items) {
        assertThat(totals.amount()).isEqualByComparingTo(amount);
        assertThat(totals.items()).isEqualTo(items);
    }

    @Test
    @DisplayName("each figure of one customer is what its installments still owe; a payment lowers it at once")
    void figuresOfOneCustomer() {
        is(totals(InstallmentSet.OPEN), onSigning.add(beforeDelivery).add(afterDelivery), 3);
        is(totals(InstallmentSet.OVERDUE), onSigning.add(afterDelivery), 2);
        is(totals(InstallmentSet.DUE_SOON), beforeDelivery, 1);
        is(totals(InstallmentSet.OVERDUE_RECEIVABLE), afterDelivery, 1);
        is(totals(InstallmentSet.OVERDUE_31_60), afterDelivery, 1);
        for (InstallmentSet empty : List.of(InstallmentSet.NOT_YET_DUE, InstallmentSet.OVERDUE_1_30,
                InstallmentSet.OVERDUE_61_90, InstallmentSet.OVERDUE_OVER_90)) {
            is(totals(empty), BigDecimal.ZERO, 0);
        }

        // The rows of a figure add up to it and say how late each is.
        var overdue = figures.items(InstallmentSet.OVERDUE, today, customer, null, 0, 50, null);
        assertThat(overdue.totals()).isEqualTo(totals(InstallmentSet.OVERDUE));
        assertThat(overdue.rows().items()).extracting(FinanceFigures.OpenItem::id, FinanceFigures.OpenItem::daysOverdue)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(signed.seq(1), 3),
                        org.assertj.core.groups.Tuple.tuple(signed.seq(3), 45));
        assertThat(figures.items(InstallmentSet.DUE_SOON, today, customer, null, 0, 50, "dueDate,asc").rows().items())
                .singleElement().satisfies(row -> {
                    assertThat(row.id()).isEqualTo(signed.seq(2));
                    assertThat(row.blocksHandover()).as("before delivery, its milestone came").isTrue();
                    assertThat(row.dueDate()).isNull();
                });

        // The receivables report ages the same money the same way; what is due on signing stays out of it.
        CustomerReceivable report = receivables.receivables(today, customer).getFirst();
        assertThat(report.overdue31To60()).isEqualByComparingTo(totals(InstallmentSet.OVERDUE_31_60).amount());
        assertThat(report.overdue()).isEqualByComparingTo(totals(InstallmentSet.OVERDUE_RECEIVABLE).amount());
        assertThat(report.signingOverdue()).isEqualByComparingTo(onSigning);

        // 100.000 ₫ received today on the deposit.
        BigDecimal paid = new BigDecimal("100000");
        orders.pay(customer, signed.seq(1), paid);
        is(totals(InstallmentSet.OVERDUE), onSigning.add(afterDelivery).subtract(paid), 2);
        assertThat(figures.receivedByDay(today, today, customer)).singleElement().satisfies(day -> {
            assertThat(day.day()).isEqualTo(today);
            assertThat(day.amount()).isEqualByComparingTo(paid);
            assertThat(day.count()).isEqualTo(1);
        });
        assertThat(figures.receivedByDay(today.minusDays(7), today.minusDays(1), customer)).isEmpty();

        // The contract: its value as signed, what was paid, what is owed and overdue of it.
        assertThat(figures.contracts(List.of(contractId), today)).singleElement().satisfies(c -> {
            BigDecimal value = onSigning.add(beforeDelivery).add(afterDelivery);
            assertThat(c.value()).isEqualByComparingTo(value);
            assertThat(c.paid()).isEqualByComparingTo(paid);
            assertThat(c.owed()).isEqualByComparingTo(value.subtract(paid));
            assertThat(c.overdue()).isEqualByComparingTo(onSigning.subtract(paid).add(afterDelivery));
            assertThat(c.notYetDue()).isEqualByComparingTo(beforeDelivery);
            assertThat(c.reduced()).isZero();
        });
    }

    @Test
    @DisplayName("option A: expected in 30 days is due soon over 30 days; due-or-overdue nests the overdue count; "
            + "raised is what was created in the period")
    void addedFiguresOfOneCustomer() {
        // Fixture: on signing 3 days late, before delivery reached, after delivery 45 days late.
        is(totals(InstallmentSet.DUE_30), beforeDelivery, 1);
        is(totals(InstallmentSet.DUE_OR_OVERDUE), onSigning.add(beforeDelivery).add(afterDelivery), 3);
        assertThat(totals(InstallmentSet.OVERDUE).items()).as("y of \"x (y overdue)\"")
                .isLessThanOrEqualTo(totals(InstallmentSet.DUE_OR_OVERDUE).items());

        // After delivery due on the 30th day ahead: expected, not due soon, not overdue.
        moveDueDate(signed.seq(3), today.plusDays(30));
        is(totals(InstallmentSet.DUE_30), beforeDelivery.add(afterDelivery), 2);
        is(totals(InstallmentSet.DUE_SOON), beforeDelivery, 1);
        is(totals(InstallmentSet.DUE_OR_OVERDUE), onSigning.add(beforeDelivery), 2);
        is(totals(InstallmentSet.OVERDUE), onSigning, 1);
        // The 31st day is outside the window; the 7th is due soon, so due-or-overdue too.
        moveDueDate(signed.seq(3), today.plusDays(31));
        is(totals(InstallmentSet.DUE_30), beforeDelivery, 1);
        moveDueDate(signed.seq(3), today.plusDays(FinanceFigures.DUE_SOON_DAYS));
        is(totals(InstallmentSet.DUE_OR_OVERDUE), onSigning.add(beforeDelivery).add(afterDelivery), 3);
        is(totals(InstallmentSet.DUE_30), beforeDelivery.add(afterDelivery), 2);

        // The rows of each added set add up to it.
        for (InstallmentSet set : List.of(InstallmentSet.DUE_30, InstallmentSet.DUE_OR_OVERDUE)) {
            assertThat(figures.items(set, today, customer, null, 0, 50, null).totals()).as(set.name())
                    .isEqualTo(totals(set));
        }

        // Raised: every installment of the contract signed today counts at its full amount, paid or not.
        BigDecimal value = onSigning.add(beforeDelivery).add(afterDelivery);
        FinanceFigures.MoneyCount raisedToday = figures.raised(today, today);
        assertThat(raisedToday.amount()).isGreaterThanOrEqualTo(value);
        assertThat(raisedToday.count()).isGreaterThanOrEqualTo(3);
        orders.pay(customer, signed.seq(1), new BigDecimal("100000"));
        assertThat(figures.raised(today, today).amount()).as("a payment raises nothing")
                .isEqualByComparingTo(raisedToday.amount());
        long ours = jdbc.queryForObject("""
                SELECT count(*) FROM payment.installment WHERE contract_id = ?
                   AND CAST(created_at AT TIME ZONE 'Asia/Ho_Chi_Minh' AS date) = ?""", Long.class, contractId, today);
        assertThat(ours).as("created today, so raised today and not on another day").isEqualTo(3);
    }

    private void moveDueDate(UUID installment, LocalDate due) {
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE payment.installment SET due_date = ? WHERE id = ?", due, installment);
        });
    }

    private Object read(MockHttpServletRequestBuilder request, String path) throws Exception {
        String body = mvc.asRole(Role.ACCOUNTANT, accountant, request).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString();
        return JsonPath.read(body, path);
    }

    private static BigDecimal money(Object value) {
        return new BigDecimal(String.valueOf(value));
    }

    @Test
    @DisplayName("over HTTP every figure equals the rows it opens: installments, receipts, invoices, vehicles")
    void overviewAgreesWithItsLists() throws Exception {
        orders.pay(customer, signed.seq(1), new BigDecimal("250000"));
        LocalDate from = today.minusDays(6);
        Map<String, Object> o = cast(read(get("/api/v1/reports/finance/overview").param("from", from.toString())
                .param("to", today.toString()), "$.data"));
        assertThat(o.get("asOf")).isEqualTo(today.toString());
        assertThat(o.get("currency")).isEqualTo("VND");

        Map<String, String> sets = Map.of("overdue", "OVERDUE", "dueSoon", "DUE_SOON", "open", "OPEN",
                "overdueReceivable", "OVERDUE_RECEIVABLE");
        for (var set : sets.entrySet()) {
            Map<String, Object> figure = cast(o.get(set.getKey()));
            Object listed = read(get("/api/v1/reports/finance/installments").param("set", set.getValue()),
                    "$.data.totals.amount");
            assertThat(money(listed)).as(set.getKey()).isEqualByComparingTo(money(figure.get("amount")));
        }
        // Option A's added figures open the same way.
        Map<String, String> added = Map.of("dueNext30", "DUE_30", "dueOrOverdue", "DUE_OR_OVERDUE");
        for (var set : added.entrySet()) {
            Map<String, Object> figure = cast(o.get(set.getKey()));
            Object listed = read(get("/api/v1/reports/finance/installments").param("set", set.getValue()),
                    "$.data.totals.amount");
            assertThat(money(listed)).as(set.getKey()).isEqualByComparingTo(money(figure.get("amount")));
        }
        Map<String, Object> next30 = cast(o.get("dueNext30"));
        assertThat(((Number) next30.get("days")).intValue()).isEqualTo(FinanceFigures.EXPECTED_DAYS);
        Map<String, Object> dso = cast(o.get("dso"));
        Map<String, Object> raised = cast(dso.get("raised"));
        assertThat(((Number) dso.get("periodDays")).longValue()).isEqualTo(7);
        assertThat(money(raised.get("amount"))).isPositive();
        Map<String, Object> openFigure = cast(o.get("open"));
        BigDecimal open = money(openFigure.get("amount"));
        assertThat(money(dso.get("days"))).isEqualByComparingTo(open.multiply(BigDecimal.valueOf(7))
                .divide(money(raised.get("amount")), 1, java.math.RoundingMode.HALF_UP));
        // A period ending before today has no DSO: what is open is today's.
        Map<String, Object> past = cast(read(get("/api/v1/reports/finance/overview")
                .param("from", from.minusDays(1).toString()).param("to", today.minusDays(1).toString()), "$.data"));
        Map<String, Object> pastDso = cast(past.get("dso"));
        assertThat(pastDso.get("days")).isNull();

        Map<String, Object> aging = cast(o.get("aging"));
        Object bucket = read(get("/api/v1/reports/finance/installments").param("set", "OVERDUE_31_60"),
                "$.data.totals.amount");
        assertThat(money(aging.get("overdue31To60"))).isEqualByComparingTo(money(bucket));

        List<Map<String, Object>> days = cast(o.get("receivedByDay"));
        assertThat(days).hasSize(7);
        BigDecimal sum = days.stream().map(d -> money(d.get("amount"))).reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<String, Object> received = cast(o.get("received"));
        assertThat(money(received.get("amount"))).isEqualByComparingTo(sum)
                .isGreaterThanOrEqualTo(new BigDecimal("250000"));
        Object summary = read(get("/api/v1/payment-receipts/summary").param("status", "RECORDED")
                .param("receivedFrom", from.toString()).param("receivedTo", today.toString()), "$.data.totalAmount");
        assertThat(money(received.get("amount"))).isEqualByComparingTo(money(summary));

        Map<String, Object> einvoices = cast(o.get("einvoices"));
        Object issued = read(get("/api/v1/einvoices").param("status", "ISSUED").param("issuedFrom", from.toString())
                .param("issuedTo", today.toString()), "$.data.totalElements");
        assertThat(((Number) einvoices.get("issued")).longValue()).isEqualTo(((Number) issued).longValue());

        Map<String, Object> vehicles = cast(o.get("vehicleCost"));
        Object trips = read(get("/api/v1/reports/finance/vehicle-costs").param("from", from.toString())
                .param("to", today.toString()).param("size", "200"), "$.data");
        Map<String, Object> tripPage = cast(trips);
        Map<String, Object> tripTotals = cast(tripPage.get("totals"));
        Map<String, Object> tripRows = cast(tripPage.get("rows"));
        assertThat(((Number) tripTotals.get("trips")).longValue())
                .isEqualTo(((Number) vehicles.get("trips")).longValue())
                .isEqualTo(((Number) tripRows.get("totalElements")).longValue());
    }

    @Test
    @DisplayName("contracts signed in the period: the customer's one, with what is paid, owed and overdue")
    void contractsOfThePeriod() throws Exception {
        orders.pay(customer, signed.seq(1), new BigDecimal("100000"));
        BigDecimal value = onSigning.add(beforeDelivery).add(afterDelivery);
        mvc.asRole(Role.ACCOUNTANT, accountant, get("/api/v1/reports/finance/contracts")
                        .param("from", today.minusDays(30).toString()).param("to", today.toString())
                        .param("customerId", customer.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totals.contracts").value(1))
                .andExpect(jsonPath("$.data.rows.items[0].contractNumber").value(signed.contractNumber()))
                .andExpect(jsonPath("$.data.rows.items[0].customerName").value("Công ty TNHH Lẩu Thái Phố"))
                .andExpect(jsonPath("$.data.rows.items[0].value").value(value.doubleValue()))
                .andExpect(jsonPath("$.data.rows.items[0].paid").value(100000.0))
                .andExpect(jsonPath("$.data.rows.items[0].notYetDue").value(beforeDelivery.doubleValue()));
        mvc.asRole(Role.ACCOUNTANT, accountant, get("/api/v1/reports/finance/contracts")
                        .param("from", today.minusDays(30).toString()).param("to", today.minusDays(1).toString())
                        .param("customerId", customer.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totals.contracts").value(0));
        mvc.asRole(Role.ACCOUNTANT, accountant, get("/api/v1/reports/finance/installments").param("set", "OPEN")
                        .param("contractId", contractId.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totals.items").value(3));
    }

    @Test
    @DisplayName("reporting-finance:READ is the accountant's, the Sales Manager's and the administrator's; a bad period "
            + "or set is a 400")
    void permissionsAndRefusals() throws Exception {
        String overview = "/api/v1/reports/finance/overview";
        UUID admin = staff("SYSTEM_ADMIN");
        UUID sales = staff("SALES_STAFF");
        UUID manager = staff("WAREHOUSE_MANAGER");
        mvc.asRole(Role.SYSTEM_ADMIN, admin, get(overview).param("from", today.toString())
                .param("to", today.toString())).andExpect(status().isOk());
        // The Sales Manager reads it too (V20270325000400, owner decision 2026-12-05).
        UUID salesManager = staff("SALES_MANAGER");
        mvc.asRole(Role.SALES_MANAGER, salesManager, get(overview).param("from", today.toString())
                .param("to", today.toString())).andExpect(status().isOk());
        mvc.asRole(Role.SALES_MANAGER, salesManager, get("/api/v1/reports/finance/installments")
                .param("set", "DUE_OR_OVERDUE")).andExpect(status().isOk());
        for (var who : List.of(Map.entry(Role.SALES_STAFF, sales), Map.entry(Role.WAREHOUSE_MANAGER, manager))) {
            mvc.asRole(who.getKey(), who.getValue(), get(overview).param("from", today.toString())
                    .param("to", today.toString())).andExpect(status().isForbidden());
            mvc.asRole(who.getKey(), who.getValue(), get("/api/v1/reports/finance/installments").param("set", "OPEN"))
                    .andExpect(status().isForbidden());
        }
        mvc.asRole(Role.ACCOUNTANT, accountant, get(overview).param("from", today.toString())
                .param("to", today.minusDays(1).toString())).andExpect(status().isBadRequest());
        mvc.asRole(Role.ACCOUNTANT, accountant, get(overview).param("from", today.minusDays(366).toString())
                .param("to", today.toString())).andExpect(status().isBadRequest());
        mvc.asRole(Role.ACCOUNTANT, accountant, get(overview).param("from", today.minusDays(365).toString())
                .param("to", today.toString())).andExpect(status().isOk());
        mvc.asRole(Role.ACCOUNTANT, accountant, get(overview).param("from", today.toString()))
                .andExpect(status().isBadRequest());
        mvc.asRole(Role.ACCOUNTANT, accountant, get("/api/v1/reports/finance/installments"))
                .andExpect(status().isBadRequest());
        mvc.asRole(Role.ACCOUNTANT, accountant, get("/api/v1/reports/finance/installments").param("set", "OPEN")
                .param("sort", "amount")).andExpect(status().isBadRequest());
        mvc.asRole(Role.ACCOUNTANT, accountant, get("/api/v1/reports/finance/contracts")
                .param("from", today.toString()).param("to", today.toString()).param("sort", "customerName"))
                .andExpect(status().isBadRequest());
    }

    @SuppressWarnings("unchecked")
    private static <T> T cast(Object value) {
        return (T) value;
    }
}
