package com.stockflow.fulfillment.internal.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.OrderShippingWarehouseChanged;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.support.Await;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StockedSkus;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static com.stockflow.support.DemoData.WAREHOUSE_HCM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Role screens W-3..W-6 (decisions B1, B2) through the real filter chain, the event publication registry and the
 * database: an order's load estimate belongs to the warehouse the order ships from. When Sales change the shipping
 * warehouse, the listener supersedes the old warehouse's estimate (the existing SUPERSEDED status), the order state
 * names it as stale with that warehouse's labels, the new warehouse's manager is told "none" (404) rather than refused
 * because of it (403), an estimate planned while the warehouse changed is not stored, and a load plan of the new
 * warehouse compares with no estimate rather than throwing. The event is published here as the order module publishes
 * it (inside the transaction of the change), and the change itself is the SQL {@code ShippingWarehouseService#choose}
 * writes, so these tests do not depend on how the chooser is built.
 *
 * <p>In this package because {@link LoadPlanEstimateComparison} is package-private.</p>
 */
@SecuredIntegrationTest
class LoadEstimateWarehouseChangeIntegrationTest {

    private static final String BASE = "/api/v1/fulfillment/load-estimates";
    private static final Duration ASYNC = Duration.ofSeconds(20);

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired EntityManagerFactory entityManagerFactory;
    @Autowired ObjectMapper json;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired LoadPlanEstimateComparison comparison;
    @Autowired OrderService orders;
    @Autowired LoadEstimates estimates;

    private SecuredMvc http;
    /** The warehouse the order is moved to, and its manager; {@code managerHcm} manages the one it leaves. */
    private UUID warehouseB;
    private String prefixB;
    private UUID managerHcm;
    private UUID managerB;
    private UUID customer;
    private UUID truck;
    private String sku;
    private UUID order;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        prefixB = "W" + UUID.randomUUID().toString().substring(0, 5).toUpperCase(Locale.ROOT);
        warehouseB = tx.execute(s -> warehouse(prefixB));
        managerHcm = user("WAREHOUSE_MANAGER", WAREHOUSE_HCM);
        managerB = user("WAREHOUSE_MANAGER", warehouseB);
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        truck = tx.execute(s -> vehicleType());
        sku = tx.execute(s -> {
            ReferenceRows.ProductRow product = ReferenceRows.product(entityManager);
            String code = product.sku() + "-W";
            StockedSkus.customerSkuOf(jdbc, customer, product.productId(), product.variantId(), code,
                    "Warehouse change fixture");
            // A table, one to a carton of 160 x 90 x 75 cm, 45 kg.
            jdbc.update("""
                    INSERT INTO inventory.uom_conversions (id, variant_id, unit_of_measure, factor,
                        weight_kg, length_cm, width_cm, height_cm, active, created_by)
                    SELECT ?, i.variant_id, 'TABLE', 1, 45, 160, 90, 75, TRUE, 'test'
                    FROM inventory.inventory_items i WHERE i.sku = ?""", Identifiers.newId(), code);
            return code;
        });
        order = tx.execute(s -> confirmedOrder(WAREHOUSE_HCM));
    }

    // ---- fixtures ------------------------------------------------------------------------------------------------

    private UUID warehouse(String prefix) {
        UUID id = Identifiers.newId();
        jdbc.update("""
                INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height,
                                                 version, created_at)
                VALUES (?, 'Moved-to warehouse', 'ACTIVE', ?, 'Somewhere', 'M', 50, 50, 0, NOW())""", id, prefix);
        return id;
    }

    private UUID user(String role, UUID... warehouses) {
        UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO identity.user_role (id, user_id, role_id, version, created_at)
                    SELECT gen_random_uuid(), ?, id, 0, NOW() FROM identity.app_role WHERE code = ?""", user, role);
            for (UUID warehouse : warehouses) {
                jdbc.update("""
                        INSERT INTO identity.user_warehouse (id, user_id, warehouse_id, version, created_at)
                        VALUES (gen_random_uuid(), ?, ?, 0, NOW())""", user, warehouse);
            }
        });
        return user;
    }

    private UUID vehicleType() {
        UUID id = Identifiers.newId();
        jdbc.update("""
                INSERT INTO fulfillment.vehicle_type (id, code, name, kind, inner_length_mm, inner_width_mm,
                    inner_height_mm, gusset_mm, max_payload_kg, available_count, is_preset, status, created_at)
                VALUES (?, ?, 'Warehouse change 40HC', 'CONTAINER', 12032, 2352, 2698, 150, 26500, 3, FALSE,
                        'ACTIVE', NOW())""",
                id, "WCH" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(Locale.ROOT));
        // BR-12 (XR-1): three of it at every warehouse, as the estimate moves between them.
        com.stockflow.support.Fleet.giveEveryWarehouse(jdbc, id, 3);
        return id;
    }

    /** A CONFIRMED order of three tables whose shipping warehouse Sales chose (17 §4.2): not released yet. */
    private UUID confirmedOrder(UUID shippingWarehouse) {
        UUID id = Identifiers.newId();
        jdbc.update("""
                INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount,
                    currency, placed_at, contract_signed_at, shipping_warehouse_id, shipping_warehouse_chosen_at,
                    shipping_warehouse_chosen_by, version, created_at)
                VALUES (?, ?, ?, ?, 'CONFIRMED', 1000, 'VND', NOW(), NOW(), ?, NOW(), ?, 0, NOW())""",
                id, "SO-20261129-" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L), customer,
                Identifiers.newId(), shippingWarehouse, managerHcm);
        jdbc.update("""
                INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency)
                VALUES (?, ?, ?, 3, 1000, 'VND')""", Identifiers.newId(), id, sku);
        return id;
    }

    private String orderNumber() {
        return jdbc.queryForObject("SELECT order_number FROM ordering.customer_order WHERE id = ?", String.class, order);
    }

    /** Sales move the order to {@code warehouse}: the columns {@code ShippingWarehouseService#choose} writes. */
    private void moveTo(UUID warehouse) {
        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.customer_order SET shipping_warehouse_id = ?, "
                + "shipping_warehouse_chosen_at = NOW(), version = version + 1 WHERE id = ?", warehouse, order));
    }

    /** What {@code order} publishes, in the change's transaction, when the warehouse really changed (B4). */
    private void published(UUID from, UUID to) {
        tx.executeWithoutResult(s -> publisher.publishEvent(new OrderShippingWarehouseChanged(order, orderNumber(),
                from, to, null, Instant.now())));
    }

    /** The listener has handled every publication of this order's change: completed in the registry. */
    private void listenerDone() {
        Await.until("the warehouse change is handled by fulfillment", ASYNC, () -> jdbc.queryForObject("""
                SELECT count(*) FROM event_publication
                 WHERE listener_id LIKE '%ShippingWarehouseChangedListener%' AND serialized_event LIKE ?
                   AND completion_date IS NULL""", Integer.class, "%" + order + "%") == 0);
    }

    private String body() {
        return """
                {"sources":[{"type":"ORDER","id":"%s"}],"vehicleTypeIds":["%s"],"selectionMode":"SINGLE_TYPE"}"""
                .formatted(order, truck);
    }

    private ResultActions as(Role role, UUID user, MockHttpServletRequestBuilder request) throws Exception {
        return http.asRole(role, user, request);
    }

    private JsonNode estimate(UUID manager) throws Exception {
        return data(as(Role.WAREHOUSE_MANAGER, manager, post(BASE).contentType(MediaType.APPLICATION_JSON)
                .content(body())).andExpect(status().isCreated()));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).get("data");
    }

    private String statusOf(String estimateId) {
        return jdbc.queryForObject("SELECT status FROM fulfillment.load_estimate WHERE id = ?::uuid", String.class,
                estimateId);
    }

    private int currentRows() {
        return jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_estimate WHERE source_id = ? "
                + "AND status = 'CURRENT'", Integer.class, order);
    }

    private static CurrentUser managerOf(UUID warehouse, String prefix) {
        return new CurrentUser(UUID.randomUUID(), "kho", Set.of(Role.WAREHOUSE_MANAGER), Set.of(),
                DataScope.WAREHOUSE, Set.of(prefix), Set.of(warehouse));
    }

    // ---- scenarios -----------------------------------------------------------------------------------------------

    @Test
    @DisplayName("stale estimate after a warehouse change: the listener supersedes it, the order state names it stale "
            + "with the old warehouse, the new warehouse's manager gets 404 (not 403) for the current estimate and the "
            + "old warehouse's manager 403 on the order state")
    void staleEstimateAfterWarehouseChange() throws Exception {
        String old = estimate(managerHcm).path("id").asText();
        as(Role.WAREHOUSE_MANAGER, managerHcm, get(BASE + "/order-state").param("orderId", order.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.shippingWarehouseId").value(WAREHOUSE_HCM.toString()))
                .andExpect(jsonPath("$.data.current.id").value(old))
                .andExpect(jsonPath("$.data.stale").doesNotExist());

        moveTo(warehouseB);
        // Before the listener ran, the reads already answer for the new warehouse: the old row is still CURRENT.
        assertThat(statusOf(old)).isEqualTo("CURRENT");
        as(Role.WAREHOUSE_MANAGER, managerB, get(BASE).param("sourceType", "ORDER").param("sourceId", order.toString()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_ESTIMATE_NOT_FOUND"));
        as(Role.WAREHOUSE_MANAGER, managerB, get(BASE + "/order-state").param("orderId", order.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stale.estimateId").value(old));

        published(WAREHOUSE_HCM, warehouseB);
        listenerDone();
        assertThat(statusOf(old)).isEqualTo("SUPERSEDED");
        assertThat(currentRows()).isZero();

        String hcmName = jdbc.queryForObject("SELECT name FROM warehouse.warehouse WHERE id = ?", String.class,
                WAREHOUSE_HCM);
        JsonNode state = data(as(Role.WAREHOUSE_MANAGER, managerB, get(BASE + "/order-state")
                .param("orderId", order.toString())).andExpect(status().isOk()));
        assertThat(state.path("orderId").asText()).isEqualTo(order.toString());
        assertThat(state.path("shippingWarehouseId").asText()).isEqualTo(warehouseB.toString());
        assertThat(state.has("current")).as("no current estimate: absent from the JSON").isFalse();
        JsonNode stale = state.path("stale");
        assertThat(stale.path("estimateId").asText()).isEqualTo(old);
        assertThat(stale.path("warehouseId").asText()).isEqualTo(WAREHOUSE_HCM.toString());
        assertThat(stale.path("warehouseCode").asText()).isEqualTo("HCM");
        assertThat(stale.path("warehouseName").asText()).isEqualTo(hcmName);
        assertThat(stale.hasNonNull("createdAt")).isTrue();
        assertThat(json.convertValue(stale, java.util.Map.class).keySet()).as("labels only, never the old figures")
                .containsOnly("estimateId", "warehouseId", "warehouseCode", "warehouseName", "createdAt",
                        "createdBy");

        as(Role.WAREHOUSE_MANAGER, managerB, get(BASE).param("sourceType", "ORDER").param("sourceId", order.toString()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("LOAD_ESTIMATE_NOT_FOUND"));
        as(Role.WAREHOUSE_MANAGER, managerHcm, get(BASE + "/order-state").param("orderId", order.toString()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));
        as(Role.WAREHOUSE_MANAGER, managerHcm, get(BASE).param("sourceType", "ORDER")
                        .param("sourceId", order.toString()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));

        // The new manager estimates again: current at their warehouse, nothing stale any more.
        String fresh = estimate(managerB).path("id").asText();
        as(Role.WAREHOUSE_MANAGER, managerB, get(BASE + "/order-state").param("orderId", order.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.current.id").value(fresh))
                .andExpect(jsonPath("$.data.current.warehouseId").value(warehouseB.toString()))
                .andExpect(jsonPath("$.data.stale").doesNotExist());
    }

    @Test
    @DisplayName("an estimate racing a warehouse change (the change commits between planning and storing): 409 "
            + "under the order's row lock, and no CURRENT estimate of the old warehouse is stored")
    void estimateRacingWarehouseChange() throws Exception {
        try (Connection holder = jdbc.getDataSource().getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement lock = holder.prepareStatement(
                    "SELECT id FROM ordering.customer_order WHERE id = ? FOR UPDATE")) {
                lock.setObject(1, order);
                lock.executeQuery();
            }
            CompletableFuture<ResultActions> request = CompletableFuture.supplyAsync(() -> {
                try {
                    return as(Role.WAREHOUSE_MANAGER, managerHcm, post(BASE).contentType(MediaType.APPLICATION_JSON)
                            .content(body()));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            // The request has read the order at HCM and planned; it now waits for the order's row lock.
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted AND pid <> pg_backend_pid()",
                    Integer.class) == 0) {
                if (request.isDone()) {
                    throw new AssertionError("the request did not wait for the order's lock: "
                            + request.join().andReturn().getResponse().getContentAsString());
                }
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.sleep(50);
            }
            // Sales change the warehouse, as choose does, under the order's lock, and commit.
            try (PreparedStatement change = holder.prepareStatement(
                    "UPDATE ordering.customer_order SET shipping_warehouse_id = ?, version = version + 1 WHERE id = ?")) {
                change.setObject(1, warehouseB);
                change.setObject(2, order);
                change.executeUpdate();
            }
            holder.commit();
            request.get(30, TimeUnit.SECONDS)
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE"));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_estimate WHERE source_id = ?",
                Integer.class, order)).as("nothing saved").isZero();
    }

    @Test
    @DisplayName("the listener handled after an estimate at the new warehouse leaves that estimate CURRENT; a "
            + "redelivered event changes nothing")
    void listenerSparesTheNewWarehouseAndRedeliveryIsANoOp() throws Exception {
        String old = estimate(managerHcm).path("id").asText();
        moveTo(warehouseB);
        // The new manager estimates before the change's event is handled: storing supersedes the old row itself.
        String fresh = estimate(managerB).path("id").asText();
        assertThat(statusOf(old)).isEqualTo("SUPERSEDED");

        published(WAREHOUSE_HCM, warehouseB);
        listenerDone();
        assertThat(statusOf(fresh)).isEqualTo("CURRENT");

        Instant modified = jdbc.queryForObject("SELECT last_modified_at FROM fulfillment.load_estimate WHERE id = "
                + "?::uuid", java.sql.Timestamp.class, old).toInstant();
        published(WAREHOUSE_HCM, warehouseB);
        listenerDone();
        assertThat(statusOf(fresh)).isEqualTo("CURRENT");
        assertThat(statusOf(old)).isEqualTo("SUPERSEDED");
        assertThat(jdbc.queryForObject("SELECT last_modified_at FROM fulfillment.load_estimate WHERE id = ?::uuid",
                java.sql.Timestamp.class, old).toInstant()).as("nothing written again").isEqualTo(modified);
        assertThat(currentRows()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_estimate WHERE source_id = ?",
                Integer.class, order)).isEqualTo(2);
    }

    @Test
    @DisplayName("a redelivered change event after the listener superseded the old estimate is a no-op")
    void redeliveredEventIsANoOp() throws Exception {
        String old = estimate(managerHcm).path("id").asText();
        moveTo(warehouseB);
        published(WAREHOUSE_HCM, warehouseB);
        listenerDone();
        assertThat(statusOf(old)).isEqualTo("SUPERSEDED");

        published(WAREHOUSE_HCM, warehouseB);
        listenerDone();
        assertThat(statusOf(old)).isEqualTo("SUPERSEDED");
        assertThat(currentRows()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_estimate WHERE source_id = ?",
                Integer.class, order)).isEqualTo(1);
    }

    @Test
    @DisplayName("load plan comparison at the new warehouse: an order whose CURRENT estimate is still the old "
            + "warehouse's is compared 'without', and a manager of the new warehouse is never refused OUT_OF_DATA_SCOPE")
    void loadPlanComparisonAtTheNewWarehouse() throws Exception {
        String old = estimate(managerHcm).path("id").asText();
        // Moved to B and released there before the change's event was handled: the HCM row is still CURRENT.
        tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE ordering.customer_order SET shipping_warehouse_id = ?, warehouse_id = ?,
                       status = 'READY_TO_FULFILL', released_at = NOW(), released_by = ?, version = version + 1
                 WHERE id = ?""", warehouseB, warehouseB, managerB, order));
        assertThat(statusOf(old)).isEqualTo("CURRENT");
        OrderSummary released = orders.findById(order).orElseThrow();

        LoadPlans.EstimateComparison atB = WithCurrentUser.call(managerOf(warehouseB, prefixB), DataScope.WAREHOUSE,
                () -> comparison.compare(List.of(released), List.of(), List.of()));
        assertThat(atB.notEstimated()).containsExactly(order);
        assertThat(atB.estimateIds()).isEmpty();
        assertThat(atB.flags()).containsExactly("NO_ESTIMATE");

        // The same order's estimate made at B is compared.
        String fresh = estimate(managerB).path("id").asText();
        LoadPlans.EstimateComparison withOwn = WithCurrentUser.call(managerOf(warehouseB, prefixB),
                DataScope.WAREHOUSE, () -> comparison.compare(List.of(released), List.of(), List.of()));
        assertThat(withOwn.estimateIds()).containsExactly(UUID.fromString(fresh));
        assertThat(withOwn.notEstimated()).isEmpty();
    }

    @Test
    @DisplayName("Sales (no fulfillment-load-estimates grant since V20270130000100) are refused every load-estimate "
            + "endpoint: 403")
    void salesAreRefusedEveryEndpoint() throws Exception {
        String id = estimate(managerHcm).path("id").asText();
        UUID sales = user("SALES_STAFF");
        as(Role.SALES_STAFF, sales, post(BASE).contentType(MediaType.APPLICATION_JSON).content(body()))
                .andExpect(status().isForbidden());
        as(Role.SALES_STAFF, sales, post(BASE + "/trial").contentType(MediaType.APPLICATION_JSON).content("""
                {"lines":[{"name":"Box","lengthMm":600,"widthMm":400,"heightMm":300,"quantity":1,\
                "totalWeightKg":1,"rotatable":true}],"vehicleTypeIds":["%s"]}""".formatted(truck)))
                .andExpect(status().isForbidden());
        as(Role.SALES_STAFF, sales, get(BASE + "/" + id)).andExpect(status().isForbidden());
        as(Role.SALES_STAFF, sales, get(BASE).param("sourceType", "ORDER").param("sourceId", order.toString()))
                .andExpect(status().isForbidden());
        as(Role.SALES_STAFF, sales, get(BASE + "/order-state").param("orderId", order.toString()))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("the order state: 404 NOT_FOUND for an unknown order, 409 LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN before "
            + "a warehouse is chosen; the system admin reads any; a bounded number of statements")
    void orderStateRefusalsAndStatements() throws Exception {
        UUID admin = tx.execute(s -> ReferenceRows.user(entityManager));
        as(Role.SYSTEM_ADMIN, admin, get(BASE + "/order-state").param("orderId", UUID.randomUUID().toString()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("NOT_FOUND"));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.customer_order SET shipping_warehouse_id = NULL, "
                + "shipping_warehouse_chosen_at = NULL, shipping_warehouse_chosen_by = NULL WHERE id = ?", order));
        as(Role.SYSTEM_ADMIN, admin, get(BASE + "/order-state").param("orderId", order.toString()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN"));
        as(Role.WAREHOUSE_MANAGER, managerB, get(BASE + "/order-state").param("orderId", order.toString()))
                .andExpect(status().isConflict());

        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.customer_order SET shipping_warehouse_id = ?, "
                + "shipping_warehouse_chosen_at = NOW(), shipping_warehouse_chosen_by = ? WHERE id = ?",
                WAREHOUSE_HCM, managerHcm, order));
        estimate(managerHcm);
        moveTo(warehouseB);
        as(Role.SYSTEM_ADMIN, admin, get(BASE + "/order-state").param("orderId", order.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stale.warehouseCode").value("HCM"));

        // jpa-orm-review: a fixed number of statements - the order (its aggregate), the current row, the newest row,
        // the warehouse label - that does not grow with the estimates the order has had.
        long once = statementsOfOrderState();
        estimate(managerB);
        estimate(managerB);
        moveTo(WAREHOUSE_HCM);
        long afterMore = statementsOfOrderState();
        assertThat(afterMore).as("flat in the number of estimates").isEqualTo(once);
        assertThat(once).isLessThanOrEqualTo(8);
    }

    /** The statements one order-state read prepares, as a manager of the order's warehouse, with a stale estimate. */
    private long statementsOfOrderState() {
        UUID shipping = jdbc.queryForObject("SELECT shipping_warehouse_id FROM ordering.customer_order WHERE id = ?",
                UUID.class, order);
        CurrentUser caller = shipping.equals(warehouseB) ? managerOf(warehouseB, prefixB)
                : managerOf(WAREHOUSE_HCM, "HCM");
        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        stats.clear();
        try {
            LoadEstimates.OrderEstimateState state = WithCurrentUser.call(caller, DataScope.WAREHOUSE,
                    () -> estimates.orderState(order));
            assertThat(state.current()).isNull();
            assertThat(state.stale()).isNotNull();
            return stats.getPrepareStatementCount();
        } finally {
            stats.setStatisticsEnabled(false);
        }
    }
}
