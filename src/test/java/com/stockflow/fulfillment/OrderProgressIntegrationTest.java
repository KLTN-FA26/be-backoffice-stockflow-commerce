package com.stockflow.fulfillment;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.support.DemoData;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Quote rework B4.2 (THIET-KE-DU-LIEU k.6; LUONG-NGHIEP-VU §7.2): an order's progress by delivery batch, read by Sales
 * with the order's permission and by the customer for their own order, over the WF-05 demo orders
 * ({@code V20261222000500}, as the later demo files left them): WF5-B, two batches - the first delivered three days
 * before the build, the second on its truck at Đồng Nai.
 */
@SecuredIntegrationTest
class OrderProgressIntegrationTest {

    private static final UUID WF5_B = DemoData.demoId("demo:wf05:order:WF5-B");
    private static final UUID WF5_G = DemoData.demoId("demo:wf05:order:WF5-G");
    private static final UUID WF5_H = DemoData.demoId("demo:wf05:order:WF5-H");
    private static final UUID WF5_K = DemoData.demoId("demo:wf05:order:WF5-K");
    private static final UUID MOC = DemoData.demoId("demo:wf05:customer:MOC");
    private static final UUID LA = DemoData.demoId("demo:wf05:customer:LA");
    private static final List<String> KEYS = List.of("CONTRACT", "PAYMENT", "PRODUCTION", "RECEIVING", "PICKING",
            "CARTON_CHECK", "VEHICLE", "DEPARTED", "IN_TRANSIT", "DELIVERED");
    private static final List<String> STAGES = List.of("CONTRACT", "PAYMENT", "PREPARING", "SHIPPING", "DELIVERED");

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;

    private SecuredMvc http;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
    }

    private UUID portalAccount(UUID customerId) {
        return jdbc.queryForObject("SELECT user_id FROM customer.customer WHERE id = ?", UUID.class, customerId);
    }

    private UUID staffOf(String role, UUID warehouse) {
        UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO identity.user_role (id, user_id, role_id, version, created_at)
                    SELECT ?, ?, id, 0, NOW() FROM identity.app_role WHERE code = ?""", Identifiers.newId(), user,
                    role);
            jdbc.update("""
                    INSERT INTO identity.user_warehouse (id, user_id, warehouse_id, version, created_at)
                    VALUES (?, ?, ?, 0, NOW())""", Identifiers.newId(), user, warehouse);
        });
        return user;
    }

    private static JsonNode step(JsonNode batch, String key) {
        return StreamSupport.stream(batch.path("steps").spliterator(), false)
                .filter(s -> key.equals(s.path("key").asText())).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("Sales, holding no fulfillment permission, read a two-batch order: the delivered batch shows all ten "
            + "steps done with their dates, the batch on its truck where it stands")
    void salesReadTheTenSteps() throws Exception {
        UUID sales = tx.execute(s -> ReferenceRows.user(entityManager));
        JsonNode progress = data(http.asRole(Role.SALES_STAFF, sales, get("/api/v1/fulfillment/orders/" + WF5_B
                + "/progress")).andExpect(status().isOk()));

        assertThat(progress.path("orderId").asText()).isEqualTo(WF5_B.toString());
        assertThat(progress.path("batches")).hasSize(2);
        JsonNode first = progress.path("batches").get(0);
        assertThat(first.path("seq").asInt()).isEqualTo(1);
        assertThat(first.path("steps").findValuesAsText("key")).containsExactlyElementsOf(KEYS);
        assertThat(first.path("steps")).allSatisfy(s -> {
            assertThat(s.path("state").asText()).as(s.path("key").asText()).isEqualTo("DONE");
            assertThat(s.hasNonNull("at")).as(s.path("key").asText() + " has its date").isTrue();
        });

        JsonNode second = progress.path("batches").get(1);
        assertThat(second.path("seq").asInt()).isEqualTo(2);
        assertThat(step(second, "CONTRACT").path("state").asText()).isEqualTo("DONE");
        assertThat(step(second, "CARTON_CHECK").path("state").asText()).isEqualTo("DONE");
        assertThat(step(second, "VEHICLE").path("state").asText()).isEqualTo("DONE");
        assertThat(step(second, "DEPARTED").path("state").asText()).isEqualTo("CURRENT");
        assertThat(step(second, "DEPARTED").path("holder").path("role").asText()).isNotBlank();
        assertThat(step(second, "DELIVERED").path("state").asText()).isEqualTo("TODO");
        assertThat(step(second, "DELIVERED").hasNonNull("expectedAt")).as("the window's end").isTrue();
        assertThat(progress.toString()).doesNotContain("amount", "price", "cost");
    }

    @Test
    @DisplayName("the customer reads their own order in five stages, without holders, reasons or money; another "
            + "customer's order, and the staff view, are refused")
    void theCustomerReadsTheirOwn() throws Exception {
        UUID moc = portalAccount(MOC);
        JsonNode mine = data(http.asCustomer(moc, get("/api/v1/fulfillment/orders/me/" + WF5_B + "/progress"))
                .andExpect(status().isOk()));
        assertThat(mine.path("batches")).hasSize(2);
        JsonNode first = mine.path("batches").get(0);
        assertThat(first.path("stages").findValuesAsText("key")).containsExactlyElementsOf(STAGES);
        assertThat(first.path("stages")).allSatisfy(s -> assertThat(s.path("state").asText()).isEqualTo("DONE"));
        JsonNode second = mine.path("batches").get(1);
        assertThat(second.path("stages").get(2).path("state").asText()).as("PREPARING").isEqualTo("DONE");
        assertThat(second.path("stages").get(3).path("state").asText()).as("SHIPPING").isEqualTo("CURRENT");
        assertThat(second.path("stages").get(3).path("yourTurn").asBoolean()).isFalse();
        String text = mine.toString();
        assertThat(text).doesNotContain("holder", "stuckReason", "userName", "amount", "price", "cost", "PRODUCER",
                "WAREHOUSE", "DRIVER", "HOLD_", "Tài xế");

        UUID la = portalAccount(LA);
        http.asCustomer(la, get("/api/v1/fulfillment/orders/me/" + WF5_B + "/progress"))
                .andExpect(status().isNotFound());
        http.asCustomer(moc, get("/api/v1/fulfillment/orders/" + WF5_B + "/progress"))
                .andExpect(status().isForbidden());
        http.asCustomer(moc, get("/api/v1/fulfillment/orders/me/" + UUID.randomUUID() + "/progress"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("SOAT-CODE-4 #11: a DRAFT order is not the customer's to read; a staff sign-in has no own orders")
    void draftsAndStaffOnTheCustomerPath() throws Exception {
        List<java.util.Map<String, Object>> drafts = jdbc.queryForList("""
                SELECT o.id, c.user_id FROM ordering.customer_order o JOIN customer.customer c ON c.id = o.customer_id
                 WHERE o.status = 'DRAFT' AND c.user_id IS NOT NULL ORDER BY o.id LIMIT 1""");
        assertThat(drafts).as("the demo has a DRAFT order of a customer with a portal account").isNotEmpty();
        UUID draft = (UUID) drafts.get(0).get("id");
        UUID owner = (UUID) drafts.get(0).get("user_id");
        http.asCustomer(owner, get("/api/v1/fulfillment/orders/me/" + draft + "/progress"))
                .andExpect(status().isNotFound());

        // The staff view of the same draft: one batch for the whole order, the contract Sales'.
        UUID sales = tx.execute(s -> ReferenceRows.user(entityManager));
        JsonNode staff = data(http.asRole(Role.SALES_STAFF, sales, get("/api/v1/fulfillment/orders/" + draft
                + "/progress")).andExpect(status().isOk()));
        assertThat(staff.path("batches")).isNotEmpty();
        assertThat(step(staff.path("batches").get(0), "CONTRACT").path("state").asText()).isEqualTo("CURRENT");

        String body = http.asRole(Role.SALES_STAFF, sales, get("/api/v1/fulfillment/orders/me/" + WF5_B
                + "/progress")).andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
        assertThat(body).contains("CUSTOMER_NOT_FOUND");
    }

    @Test
    @DisplayName("a warehouse manager reads the orders of their warehouses only")
    void aWarehouseManagerReadsTheirWarehouse() throws Exception {
        UUID dni = jdbc.queryForObject("SELECT shipping_warehouse_id FROM ordering.customer_order WHERE id = ?",
                UUID.class, WF5_B);
        UUID there = staffOf("WAREHOUSE_MANAGER", dni);
        http.asRole(Role.WAREHOUSE_MANAGER, there, get("/api/v1/fulfillment/orders/" + WF5_B + "/progress"))
                .andExpect(status().isOk());
        UUID elsewhere = staffOf("WAREHOUSE_MANAGER", DemoData.WAREHOUSE_HCM);
        http.asRole(Role.WAREHOUSE_MANAGER, elsewhere, get("/api/v1/fulfillment/orders/" + WF5_B + "/progress"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("the statements do not grow with the rows: orders of one or two batches, one or two shipments and "
            + "vehicles, delivered, with exceptions or on their way, read as many statements")
    void aFixedStatementCount() throws Exception {
        UUID sales = tx.execute(s -> ReferenceRows.user(entityManager));
        String token = http.token(Role.SALES_STAFF, sales);
        List<UUID> orders = List.of(WF5_G, WF5_B, WF5_H, WF5_K);
        // Warm up each (first-call caches: authorisation, metadata), then count each on this thread.
        for (UUID order : orders) {
            mvc.perform(get("/api/v1/fulfillment/orders/" + order + "/progress").header("Authorization", token))
                    .andExpect(status().isOk());
        }
        java.util.Map<UUID, Long> counted = new java.util.LinkedHashMap<>();
        for (UUID order : orders) {
            counted.put(order, statements(() -> mvc.perform(get("/api/v1/fulfillment/orders/" + order + "/progress")
                    .header("Authorization", token)).andExpect(status().isOk())));
        }
        assertThat(rows("""
                SELECT count(*) FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? AND c.status <> 'CANCELLED'""", WF5_B)).isEqualTo(2);
        assertThat(rows("SELECT count(*) FROM fulfillment.shipment WHERE order_id = ? AND status <> 'CANCELLED'",
                WF5_B)).as("WF5-B: a shipment per batch").isEqualTo(2);
        assertThat(rows("""
                SELECT count(DISTINCT COALESCE(s.load_id, ds.load_id)) FROM fulfillment.shipment s
                  LEFT JOIN fulfillment.dispatch_load_shipment ds ON ds.shipment_id = s.id
                 WHERE s.order_id = ?""", WF5_B)).as("WF5-B: on two vehicles").isEqualTo(2);
        assertThat(rows("SELECT count(*) FROM fulfillment.shipment WHERE order_id = ? AND status <> 'CANCELLED'",
                WF5_G)).isEqualTo(1);
        // One batch, one shipment and vehicle (G) against two of each (B), and a delivered order (K): the same number.
        assertThat(List.of(counted.get(WF5_B), counted.get(WF5_K))).as("statements per order %s", counted)
                .containsOnly(counted.get(WF5_G));
        // An order with a shipment delivered with exceptions (H) reads one statement more, once whatever its lines:
        // the delivery schedule fetches those shipments' settled lines only when there is one
        // (OrderShipmentJpaRepository, one statement for every order) - a kind of fact, not a row.
        assertThat(counted.get(WF5_H)).as("statements per order %s", counted).isEqualTo(counted.get(WF5_G) + 1);
        // 30 measured on 15/12/2026 (29 before the follow-ups' statement), the request's own (authentication, user
        // lookup) included; 31 for WF5-H.
        assertThat(counted.get(WF5_G)).as("a small fixed number").isLessThanOrEqualTo(35);
    }

    private long rows(String sql, UUID order) {
        return jdbc.queryForObject(sql, Long.class, order);
    }

    /** The SQL statements Hibernate and JdbcTemplate run on this thread during {@code call}. */
    private static long statements(ThrowingRunnable call) throws Exception {
        String thread = Thread.currentThread().getName();
        List<Logger> loggers = new ArrayList<>();
        List<Level> levels = new ArrayList<>();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        for (String name : List.of("org.hibernate.SQL", "org.springframework.jdbc.core.JdbcTemplate")) {
            Logger logger = (Logger) LoggerFactory.getLogger(name);
            loggers.add(logger);
            levels.add(logger.getLevel());
            logger.setLevel(Level.DEBUG);
            logger.addAppender(appender);
        }
        try {
            call.run();
        } finally {
            for (int i = 0; i < loggers.size(); i++) {
                loggers.get(i).detachAppender(appender);
                loggers.get(i).setLevel(levels.get(i));
            }
        }
        return appender.list.stream().filter(e -> thread.equals(e.getThreadName()))
                .filter(e -> e.getLoggerName().equals("org.hibernate.SQL")
                        || e.getFormattedMessage().startsWith("Executing")).count();
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
