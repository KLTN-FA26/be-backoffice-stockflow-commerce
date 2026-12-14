package com.stockflow.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.SecuredProductionReceiptTest;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Role screens §C-Q in the payment module (Q-9, Q-10): the installments and the refunds kept to the customers the caller
 * owns or covers today ({@code responsibleToMe}, QUYET-DINH B4), over HTTP with the real security chain.
 *
 * <p>Who asks, as in {@code OrderWorkQueueFilterIntegrationTest}: the owner of {@code mine}, a stand-in whose cover is
 * in force today, a former stand-in whose cover ended, another salesperson (owner of {@code theirs}), and a Sales
 * Manager, who answers for no customer in particular. A manager's 200 with an empty page shows the service answered
 * without the query: the query refuses an empty set of customers.</p>
 *
 * <p>The installments are a signed contract's, through {@link ConfirmedOrders}: the whole total due on signing, due
 * today. One of them is made overdue by moving its due day back, and each signed order is given what a cancellation
 * leaves to refund, by SQL with the triggers off (as {@code OverdueInstallmentNoticeIntegrationTest} moves a due
 * day): how an order comes to be cancelled is not this test's subject.</p>
 */
@SecuredProductionReceiptTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaymentWorkQueueFilterIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired Clock clock;

    private SecuredMvc http;

    private UUID owner;
    private UUID standIn;
    private UUID formerStandIn;
    private UUID otherSale;
    private UUID manager;

    private UUID dueToday;
    private UUID overdue;
    private UUID theirDueToday;
    private UUID refundOrder;
    private UUID theirRefundOrder;

    @BeforeAll
    void world() {
        LocalDate today = BusinessCalendar.date(clock.instant());
        SalesOwners people = new SalesOwners(context);
        ConfirmedOrders ours = new ConfirmedOrders(context);
        ConfirmedOrders others = new ConfirmedOrders(context);
        owner = ours.sales().userId();
        otherSale = others.sales().userId();
        standIn = people.salesperson();
        formerStandIn = people.salesperson();
        manager = people.account("SALES_MANAGER");
        UUID mine = customer();
        UUID theirs = customer();
        ours.ownCustomer(mine);
        others.ownCustomer(theirs);
        people.cover(owner, standIn, today);
        sql("""
                INSERT INTO identity.staff_cover (id, user_id, cover_user_id, from_date, to_date, reason, status,
                                                  arranged_by, version, created_at)
                VALUES (?, ?, ?, ?, ?, 'test', 'ACTIVE', ?, 0, NOW())""", Identifiers.newId(), owner, formerStandIn,
                today.minusDays(5), today.minusDays(3), owner);

        CustomerSkuRows.Issued mySku = CustomerSkuRows.issue(jdbc, tx, entityManager, mine, 10);
        CustomerSkuRows.Issued theirSku = CustomerSkuRows.issue(jdbc, tx, entityManager, theirs, 10);
        ConfirmedOrders.Signed first = ours.signed(mine, ConfirmedOrders.Line.cartons(mySku, 2, 10_000));
        ConfirmedOrders.Signed second = ours.signed(mine, ConfirmedOrders.Line.cartons(mySku, 2, 10_000));
        ConfirmedOrders.Signed theirOrder = others.signed(theirs, ConfirmedOrders.Line.cartons(theirSku, 2, 10_000));
        dueToday = first.installmentIds().getFirst();
        overdue = second.installmentIds().getFirst();
        theirDueToday = theirOrder.installmentIds().getFirst();
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE payment.installment SET due_date = ? WHERE id = ?", today.minusDays(2), overdue);
        });

        refundOrder = refundable(first);
        theirRefundOrder = refundable(theirOrder);
    }

    @BeforeEach
    void signIn() {
        http = new SecuredMvc(mvc, decoder);
    }

    @Test
    @DisplayName("Q-9 installments responsibleToMe: the owner and the stand-in in force see the owner's customer's "
            + "installments, the stand-in whose cover ended and the other Sale do not, a manager sees none")
    void installmentsResponsibleToMeFollowsOwnerAndCoverOfToday() throws Exception {
        String path = "/api/v1/installments";
        Set<String> ours = ids(dueToday, overdue);

        assertThat(rows(Role.SALES_STAFF, owner, path, "installmentId", mine())).isEqualTo(ours);
        assertThat(rows(Role.SALES_STAFF, standIn, path, "installmentId", mine())).isEqualTo(ours);
        assertThat(rows(Role.SALES_STAFF, formerStandIn, path, "installmentId", mine())).isEmpty();
        assertThat(rows(Role.SALES_STAFF, otherSale, path, "installmentId", mine())).isEqualTo(ids(theirDueToday));
        assertThat(rows(Role.SALES_MANAGER, manager, path, "installmentId", mine())).isEmpty();
    }

    @Test
    @DisplayName("Q-9 responsibleToMe narrows the accountant's search too: a number search that finds the other "
            + "Sale's order finds nothing of it for the owner")
    void installmentsResponsibleToMeNarrowsTheSearch() throws Exception {
        String number = jdbc.queryForObject("SELECT order_number FROM payment.installment WHERE id = ?", String.class,
                theirDueToday);
        assertThat(rows(Role.SALES_STAFF, otherSale, "/api/v1/installments", "installmentId",
                Map.of("search", List.of(number), "responsibleToMe", List.of("true")))).isEqualTo(ids(theirDueToday));
        assertThat(rows(Role.SALES_STAFF, owner, "/api/v1/installments", "installmentId",
                Map.of("search", List.of(number), "responsibleToMe", List.of("true")))).isEmpty();
    }

    @Test
    @DisplayName("Q-9 tiles - count equals list: owing=true&responsibleToMe=true and owing=true&overdue=true&"
            + "responsibleToMe=true")
    void installmentTilesCountEqualsList() throws Exception {
        assertTile(owner, "/api/v1/installments", "installmentId", Map.of("owing", List.of("true"),
                "responsibleToMe", List.of("true")), ids(dueToday, overdue));
        assertTile(owner, "/api/v1/installments", "installmentId", Map.of("owing", List.of("true"),
                "overdue", List.of("true"), "responsibleToMe", List.of("true")), ids(overdue));
        assertTile(standIn, "/api/v1/installments", "installmentId", Map.of("owing", List.of("true"),
                "overdue", List.of("true"), "responsibleToMe", List.of("true")), ids(overdue));
        assertTile(otherSale, "/api/v1/installments", "installmentId", Map.of("owing", List.of("true"),
                "overdue", List.of("true"), "responsibleToMe", List.of("true")), Set.of());
    }

    @Test
    @DisplayName("Q-10 refunds responsibleToMe: the owner and the stand-in in force see the owner's customer's orders "
            + "to refund, the stand-in whose cover ended and the other Sale do not, a manager sees none; count equals "
            + "list")
    void refundsResponsibleToMeFollowsOwnerAndCoverOfToday() throws Exception {
        String path = "/api/v1/refunds";

        assertThat(rows(Role.SALES_STAFF, owner, path, "orderId", mine())).isEqualTo(ids(refundOrder));
        assertThat(rows(Role.SALES_STAFF, standIn, path, "orderId", mine())).isEqualTo(ids(refundOrder));
        assertThat(rows(Role.SALES_STAFF, formerStandIn, path, "orderId", mine())).isEmpty();
        assertThat(rows(Role.SALES_STAFF, otherSale, path, "orderId", mine())).isEqualTo(ids(theirRefundOrder));
        assertThat(rows(Role.SALES_MANAGER, manager, path, "orderId", mine())).isEmpty();
        assertTile(owner, path, "orderId", Map.of("outstanding", List.of("true"), "responsibleToMe", List.of("true")),
                ids(refundOrder));
    }

    // ---------------------------------------------------------------------------------------------- reading

    private static Map<String, List<String>> mine() {
        return Map.of("responsibleToMe", List.of("true"));
    }

    private static Set<String> ids(UUID... ids) {
        Set<String> all = new LinkedHashSet<>();
        for (UUID id : ids) {
            all.add(id.toString());
        }
        return all;
    }

    private void assertTile(UUID user, String path, String idField, Map<String, List<String>> params,
                            Set<String> expected) throws Exception {
        Set<String> listed = rows(Role.SALES_STAFF, user, path, idField, params);
        assertThat(listed).as(path + " " + params).isEqualTo(expected);
        assertThat(page(Role.SALES_STAFF, user, path, params, 0, 1).path("totalElements").asLong())
                .as("count of " + path + " " + params).isEqualTo(listed.size());
    }

    private Set<String> rows(Role role, UUID user, String path, String idField, Map<String, List<String>> params)
            throws Exception {
        Set<String> found = new LinkedHashSet<>();
        int page = 0;
        JsonNode data;
        do {
            data = page(role, user, path, params, page++, 200);
            data.path("items").forEach(item -> found.add(item.path(idField).asText()));
        } while (data.path("hasNext").asBoolean());
        return found;
    }

    private JsonNode page(Role role, UUID user, String path, Map<String, List<String>> params, int page, int size)
            throws Exception {
        MockHttpServletRequestBuilder request = get(path).param("page", String.valueOf(page))
                .param("size", String.valueOf(size));
        params.forEach((name, values) -> request.param(name, values.toArray(String[]::new)));
        String body = http.asRole(role, user, request).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(body).path("data");
    }

    // ---------------------------------------------------------------------------------------------- the world

    private UUID customer() {
        return tx.execute(s -> ReferenceRows.customer(entityManager));
    }

    /**
     * What a cancellation of the signed order would leave to refund: 100,000 VND collected, no fee, all of it
     * refundable (the settlement row as {@code PaymentService.settleCancellation} writes it), and the customer's payable
     * it opens (P8, {@code OrderSettlementService.save}): the refunds list reads the payables.
     */
    private UUID refundable(ConfirmedOrders.Signed signed) {
        UUID settlement = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("""
                    INSERT INTO payment.order_settlement (id, order_id, contract_id, customer_id, order_number,
                        contract_number, kind, source_id, currency, collected_amount, surplus_amount,
                        refundable_amount, settled_at)
                    SELECT ?, o.id, k.id, o.customer_id, o.order_number, k.contract_number, 'ORDER_CANCELLED', o.id,
                           'VND', 100000, 100000, 100000, NOW()
                      FROM ordering.customer_order o
                      JOIN ordering.sales_contract k ON k.order_id = o.id AND k.status <> 'CANCELLED'
                     WHERE o.id = ?""", settlement, signed.orderId());
            jdbc.update("""
                    INSERT INTO payment.customer_payable (id, order_id, customer_id, order_number, currency,
                        source_kind, settlement_id, amount)
                    SELECT ?, s.order_id, s.customer_id, s.order_number, s.currency, 'SETTLEMENT', s.id,
                           s.refundable_amount
                      FROM payment.order_settlement s
                     WHERE s.id = ?""", Identifiers.newId(), settlement);
        });
        return signed.orderId();
    }

    /** Hikari runs without auto-commit: a write outside a transaction would be rolled back. */
    private void sql(String statement, Object... values) {
        tx.executeWithoutResult(s -> jdbc.update(statement, values));
    }
}
