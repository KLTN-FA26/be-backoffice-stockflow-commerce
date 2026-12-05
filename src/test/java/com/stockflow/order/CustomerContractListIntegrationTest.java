package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.DataScope;
import com.stockflow.order.internal.service.CustomerContractListService;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.payment.api.PaymentService;
import com.stockflow.support.Await;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Exercises ownership through the real permission chain and visibility against the same service that serves detail.
 * Existing fixtures draw up real contracts so database transitions and customer-owned SKU rules remain exercised.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class CustomerContractListIntegrationTest {

    @Autowired org.springframework.test.web.servlet.MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @MockitoSpyBean NamedParameterJdbcTemplate sql;
    @MockitoSpyBean PaymentService payments;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired EntityManagerFactory entityManagerFactory;
    @Autowired ApplicationContext context;
    @Autowired SalesContracts contracts;
    @Autowired CustomerContractListService list;
    @Autowired ObjectMapper json;

    /** When this test began (an instance per test): only the publications of its own fixtures are waited for. */
    private final Instant started = Instant.now();

    @Test
    void ownVisibleContractsArePagedFilteredAndReadWithoutFanOut() throws Exception {
        var people = new StaffFixtures(jdbc, tx, entityManager);
        UUID user = people.staff("CUSTOMER");
        UUID customer = customer(user);
        UUID otherUser = people.staff("CUSTOMER");
        UUID other = customer(otherUser);
        var fixtures = new ConfirmedOrders(context);
        var sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50, "EXEMPT", false);
        var otherSku = CustomerSkuRows.issue(jdbc, tx, entityManager, other, 50, "EXEMPT", false);
        var line = ConfirmedOrders.Line.cartons(sku, 1, 1000);
        List<UUID> visible = new ArrayList<>();
        // Six rows make a five-row page and a twenty-five-row page materially different reads.
        for (int i = 0; i < 2; i++) {
            visible.add(fixtures.signed(customer, line).orderId());
        }
        SalesContracts.ContractView latest = null;
        for (int i = 0; i < 4; i++) {
            UUID order = fixtures.draft(customer, List.of(line));
            latest = fixtures.send(order, ConfirmedOrders.paidOnSigning(), 1);
            visible.add(order);
        }
        var sent = latest;
        contracts.requestChanges(customer, user, sent.orderId(), sent.version(),
                "Please split the goods into two deliveries");

        UUID hiddenOrder = fixtures.draft(customer, List.of(line));
        WithCurrentUser.call(fixtures.sales(), DataScope.ALL,
                () -> contracts.create(fixtures.sales(), hiddenOrder, null));
        UUID noContract = fixtures.draft(customer, List.of(line));
        UUID cancelledOrder = fixtures.draft(customer, List.of(line));
        var cancelled = fixtures.send(cancelledOrder, ConfirmedOrders.paidOnSigning(), 1);
        WithCurrentUser.call(fixtures.sales(), DataScope.ALL,
                () -> contracts.cancel(fixtures.sales(), cancelledOrder, cancelled.version(), "Superseded"));
        UUID foreignOrder = fixtures.signed(other, ConfirmedOrders.Line.cartons(otherSku, 1, 1000)).orderId();

        var http = new SecuredMvc(mvc, decoder);
        String path = "/api/v1/orders/me/contracts";
        JsonNode all = data(http.asCustomer(user, get(path).param("size", "25")));
        assertThat(all.path("totalElements").asInt()).isEqualTo(6);
        List<UUID> listed = new ArrayList<>();
        all.path("items").forEach(row -> listed.add(UUID.fromString(row.path("orderId").asText())));
        List<UUID> newest = new ArrayList<>(visible.reversed());
        assertThat(listed).containsExactlyElementsOf(newest)
                .doesNotContain(hiddenOrder, noContract, cancelledOrder, foreignOrder);
        JsonNode firstRow = all.path("items").get(0);
        assertThat(firstRow.path("status").asText()).isEqualTo("CHANGES_REQUESTED");
        assertThat(firstRow.path("id").asText()).isEqualTo(sent.id().toString());
        assertThat(firstRow.path("contractNumber").asText()).isEqualTo(sent.contractNumber());
        assertThat(firstRow.path("orderNumber").asText()).isEqualTo(sent.orderNumber());
        assertThat(firstRow.path("totalValue").decimalValue()).isEqualByComparingTo(sent.totals().totalAmount());
        assertThat(all.path("items").get(5).path("sentAt").asText()).isNotBlank();
        assertThat(all.path("items").get(5).path("signedAt").asText()).isNotBlank();
        http.asCustomer(user, get("/api/v1/orders/me/" + hiddenOrder + "/contract"))
                .andExpect(status().isNotFound());
        assertThat(contracts.customerContract(customer, sent.orderId()).status()).isEqualTo("CHANGES_REQUESTED");

        JsonNode page = data(http.asCustomer(user, get(path).param("size", "2").param("page", "1")));
        assertThat(page.path("items").get(0).path("orderId").asText()).isEqualTo(newest.get(2).toString());
        assertThat(page.path("items").size()).isEqualTo(2);
        assertThat(page.path("totalPages").asInt()).isEqualTo(3);
        assertThat(page.path("hasNext").asBoolean()).isTrue();
        assertThat(page.path("hasPrevious").asBoolean()).isTrue();
        JsonNode beyond = data(http.asCustomer(user, get(path).param("page", "99")));
        assertThat(beyond.path("items").isEmpty()).isTrue();
        assertThat(beyond.path("totalElements").asInt()).isEqualTo(6);
        assertThat(data(http.asCustomer(user, get(path).param("status", "SIGNED", "CHANGES_REQUESTED")))
                .path("totalElements").asInt()).isEqualTo(3);
        for (String search : List.of(sent.contractNumber(), sent.orderNumber())) {
            assertThat(data(http.asCustomer(user, get(path).param("search", search)))
                    .path("totalElements").asInt()).isEqualTo(1);
        }
        assertThat(data(http.asCustomer(user, get(path).param("status", "DRAFT")))
                .path("totalElements").asInt()).isZero();
        assertThat(data(http.asCustomer(otherUser, get(path))).path("totalElements").asInt()).isEqualTo(1);
        http.asCustomer(user, get(path).param("status", "UNKNOWN")).andExpect(status().isBadRequest());
        http.asCustomer(user, get(path).param("size", "201")).andExpect(status().isBadRequest());
        http.asCustomer(user, get(path).param("page", "-1")).andExpect(status().isBadRequest());
        http.anonymous(get(path)).andExpect(status().isUnauthorized());

        assertStatements(customer, 5, 5);
        assertStatements(customer, 25, 6);
    }

    @Test
    void installmentProgressShowsOutstandingAndPaidContract() throws Exception {
        var people = new StaffFixtures(jdbc, tx, entityManager);
        UUID user = people.staff("CUSTOMER");
        UUID customer = customer(user);
        var fixtures = new ConfirmedOrders(context);
        var sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50, "EXEMPT", false);
        var signed = fixtures.signed(customer, ConfirmedOrders.Line.cartons(sku, 1, 1000));
        var http = new SecuredMvc(mvc, decoder);
        String path = "/api/v1/orders/me/contracts";

        JsonNode unpaid = data(http.asCustomer(user, get(path))).path("items").get(0);
        assertThat(unpaid.path("orderId").asText()).isEqualTo(signed.orderId().toString());
        assertThat(unpaid.required("installmentsPaid").asInt()).isZero();
        assertThat(unpaid.path("installmentsTotal").asInt()).isEqualTo(1);
        assertThat(unpaid.path("nextDueDate").asText()).isEqualTo(LocalDate.now(ConfirmedOrders.VIETNAM).toString());
        assertThat(unpaid.path("nextDueAmount").decimalValue()).isEqualByComparingTo(signed.total());

        fixtures.pay(signed);
        JsonNode paid = data(http.asCustomer(user, get(path))).path("items").get(0);
        assertThat(paid.path("installmentsPaid").asInt()).isEqualTo(1);
        assertThat(paid.path("installmentsTotal").asInt()).isEqualTo(1);
        assertThat(paid.has("nextDueDate")).isFalse();
        assertThat(paid.has("nextDueAmount")).isFalse();
    }

    private UUID customer(UUID user) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, status, version, created_at)
                VALUES (?, ?, 'Contract portal customer', ?, 'ACTIVE', 0, NOW())
                """, id, user, "contract-list-" + id + "@example.com"));
        return id;
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString())
                .path("data");
    }

    /**
     * JDBC reads are invisible to Hibernate statistics, so assert both JDBC invocations and ORM statements. Hibernate's
     * statistics count every thread: the listeners the fixtures set off (the contract's chat card, its e-mails, the
     * payment reminder) finish first, or their statements are counted as the list's.
     */
    private void assertStatements(UUID customer, int size, int expectedRows) {
        Await.until("fixture listeners done", Duration.ofSeconds(15), () -> jdbc.queryForObject(
                "SELECT count(*) FROM event_publication WHERE completion_date IS NULL AND publication_date >= ?",
                Long.class, java.sql.Timestamp.from(started)) == 0);
        var stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        stats.clear();
        Mockito.clearInvocations(sql, payments);
        try {
            var rows = list.list(customer, 0, size, List.of(), null).items();
            assertThat(rows).hasSize(expectedRows);
            Mockito.verify(payments).installmentProgress(rows.stream().map(row -> row.orderId()).distinct().toList());
            var calls = Mockito.mockingDetails(sql).getInvocations();
            assertThat(calls.stream().filter(call -> call.getMethod().getName().equals("query")
                    && call.getArgument(0) instanceof String statement && statement.startsWith("SELECT c.id")))
                    .hasSize(1);
            assertThat(calls.stream().filter(call -> call.getMethod().getName().equals("queryForObject")
                    && call.getArgument(0) instanceof String statement && statement.startsWith("SELECT count(*)")
                    && call.getArgument(2) == Long.class))
                    .hasSize(1);
            assertThat(stats.getPrepareStatementCount()).isEqualTo(1);
        } finally {
            stats.setStatisticsEnabled(false);
        }
    }
}
