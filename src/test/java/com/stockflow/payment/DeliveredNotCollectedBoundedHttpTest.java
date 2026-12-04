package com.stockflow.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.service.DeliveryBatchService;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.payment.api.BatchDeliveries;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.ThreadStatements;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * BE-2 re-review N-1: the accountant's "delivered, not collected" ({@code milestone=AFTER_DELIVERY&owing=true}) leaves
 * out the installments of a batch closed with nothing delivered, and what it takes to work that out grows with the list
 * asked for, not with the book. Before the fix every open of the preset loaded every order of the system owing after
 * delivery - another customer's, an open one - to build the exclusion.
 *
 * <p>Measured as {@code .claude/skills/jpa-orm-review} says, for the same request before and after the book grows by
 * orders the request cannot show: the statements prepared on the request's thread ({@link ThreadStatements}), which
 * were flat before too (the orders were read in chunks), and the orders whose aggregates are loaded and worked out
 * ({@code DeliveryBatchService.batchDeliveriesOfOrders}, spied) - the rows that grew with the book.</p>
 *
 * <p>Each order is a real signed contract of one batch paying 100% thirty days after it ({@link ConfirmedOrders}); its
 * installment is then made due as a delivery would make it, and one order is closed, by SQL with the triggers off: how
 * goods are delivered or an order is closed is not this test's subject.</p>
 */
@SecuredIntegrationTest
// Contracts are signed with a scanned PDF, inspected as every upload is; no ClamAV runs in tests.
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false", ThreadStatements.PROPERTY})
class DeliveredNotCollectedBoundedHttpTest {

    @Autowired MockMvc mockMvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired BatchDeliveries batchDeliveries;
    /** Watched, not changed: which orders the schedule is asked to work out (each is a whole aggregate loaded). */
    @MockitoSpyBean DeliveryBatchService schedules;

    private record Owing(UUID orderId, UUID installmentId, UUID batchId) {
    }

    @Test
    @DisplayName("N-1: the preset leaves out a batch closed with nothing delivered; its statements stay the same and "
            + "it loads no other customer's order and no open order when such orders owing after delivery are added")
    void thePresetDoesNotGrowWithTheBook() throws Exception {
        SecuredMvc mvc = new SecuredMvc(mockMvc, decoder);
        ConfirmedOrders orders = new ConfirmedOrders(context);
        UUID accountant = orders.accountant();
        UUID ours = customer(orders, accountant);
        UUID others = customer(orders, accountant);
        Owing open = owingAfterDelivery(orders, ours);
        Owing closed = owingAfterDelivery(orders, ours);
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE ordering.customer_order SET status = 'CLOSED', closed_at = NOW() WHERE id = ?",
                    closed.orderId());
        });

        assertThat(preset(mvc, accountant, ours)).as("closed with nothing delivered: left out")
                .containsExactly(open.installmentId().toString());

        long small = statements(() -> preset(mvc, accountant, ours));
        for (int i = 0; i < 3; i++) {
            owingAfterDelivery(orders, others);
        }
        clearInvocations(schedules);
        long grown = statements(() -> preset(mvc, accountant, ours));
        assertThat(grown).as("statements of the preset for one customer, on the request's thread").isEqualTo(small);
        assertThat(ordersWorkedOut()).as("no other customer's order, no open order is loaded to build the "
                + "exclusion; the page's own order is, for its delivery")
                .containsOnly(closed.orderId(), open.orderId());

        // Without a customer the preset's candidates are every owing batch: open orders among them are not loaded.
        Owing another = owingAfterDelivery(orders, others);
        clearInvocations(schedules);
        assertThat(batchDeliveries.closedUndelivered(Set.of(closed.batchId(), open.batchId(), another.batchId())))
                .containsExactly(closed.batchId());
        assertThat(ordersWorkedOut()).as("only the order that can have closed").containsExactly(closed.orderId());
        assertThat(batchDeliveries.closedUndelivered(Set.of(closed.batchId(), open.batchId())))
                .containsExactly(closed.batchId());
        assertThat(preset(mvc, accountant, ours)).containsExactly(open.installmentId().toString());
    }

    // ---------------------------------------------------------------------------------------------- reading

    private interface Call {
        Object run() throws Exception;
    }

    /**
     * The statements {@code call} prepares on this thread - a MockMvc request runs on it - after one warm-up run (the
     * caches, the token): {@link ThreadStatements}, since the SessionFactory's own statistics also count the listeners
     * of the orders just signed, on other threads.
     */
    private static long statements(Call call) throws Exception {
        call.run();
        ThreadStatements.reset();
        call.run();
        return ThreadStatements.count();
    }

    /** Every order the schedule was asked to work out the batches of since the spy was last cleared. */
    @SuppressWarnings("unchecked")
    private Set<UUID> ordersWorkedOut() {
        ArgumentCaptor<Collection<UUID>> asked = ArgumentCaptor.forClass(Collection.class);
        verify(schedules, atLeast(0)).batchDeliveriesOfOrders(asked.capture());
        Set<UUID> all = new LinkedHashSet<>();
        asked.getAllValues().forEach(all::addAll);
        return all;
    }

    private Set<String> preset(SecuredMvc mvc, UUID accountant, UUID customerId) throws Exception {
        String body = mvc.asRole(Role.ACCOUNTANT, accountant, get("/api/v1/installments")
                        .param("milestone", "AFTER_DELIVERY").param("owing", "true")
                        .param("customerId", customerId.toString()).param("size", "20"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        Set<String> ids = new LinkedHashSet<>();
        JsonNode items = json.readTree(body).path("data").path("items");
        items.forEach(item -> ids.add(item.path("installmentId").asText()));
        return ids;
    }

    // ---------------------------------------------------------------------------------------------- the world

    private UUID customer(ConfirmedOrders orders, UUID accountant) {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        orders.legalProfile(customer);
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by,
                                                     approved_at)
                VALUES (?, ?, 10000000000, 30, ?, NOW())""", Identifiers.newId(), customer, accountant));
        return customer;
    }

    /**
     * A signed order of one batch paying everything thirty days after it, its installment due as the batch's delivery
     * makes it (reached today, due in thirty days, nothing paid).
     */
    private Owing owingAfterDelivery(ConfirmedOrders orders, UUID customer) {
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10);
        UUID orderId = orders.sign(orders.draft(customer, List.of(ConfirmedOrders.Line.cartons(sku, 2, 10_000))),
                List.of(new SalesContracts.Installment("After delivery", "AFTER_DELIVERY", null, new BigDecimal("100"),
                        30, 1)), 1).orderId();
        var row = jdbc.queryForMap("SELECT id, delivery_batch_id FROM payment.installment WHERE order_id = ? "
                + "AND milestone = 'AFTER_DELIVERY'", orderId);
        UUID installmentId = (UUID) row.get("id");
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE payment.installment SET status = 'DUE', reached_at = NOW(), "
                    + "due_date = CURRENT_DATE + 30 WHERE id = ?", installmentId);
        });
        return new Owing(orderId, installmentId, (UUID) row.get("delivery_batch_id"));
    }
}
