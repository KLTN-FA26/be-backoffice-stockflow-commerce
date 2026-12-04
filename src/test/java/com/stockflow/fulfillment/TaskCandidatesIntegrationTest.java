package com.stockflow.fulfillment;

import com.stockflow.common.id.Identifiers;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GET /fulfillment/task-candidates through the real filter chain, permission aspect and warehouse scope: the
 * create-task dialog's order list, readable by whoever may open a task (fulfillment-task-assignment:CREATE) - a
 * warehouse manager, who holds no sales-orders:READ - and limited to the caller's warehouses. Two warehouses made
 * here, so every list is exactly the orders of this test.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
// The same properties and mock as FulfillmentTaskContextIntegrationTest, so the application context is shared.
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class TaskCandidatesIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired com.stockflow.common.storage.FileStorage storage;
    @Autowired org.springframework.context.ApplicationContext context;
    @Autowired com.stockflow.order.api.OrderService orderService;

    private UUID north;
    private UUID south;
    private UUID coordinator;
    private UUID managerNorth;
    private UUID pickerNorth;
    private final List<UUID> rowOrders = new ArrayList<>();
    private final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);

    @BeforeEach
    void setUp() {
        north = warehouse();
        south = warehouse();
        coordinator = staff("SYSTEM_ADMIN");
        managerNorth = staff("WAREHOUSE_MANAGER", north);
        pickerNorth = staff("WAREHOUSE_STAFF", north);
    }

    @AfterEach
    void cleanUp() {
        tx.executeWithoutResult(s -> rowOrders.forEach(order -> {
            // An order past DRAFT keeps its lines (tg_order_line_frozen): a fixture rewrites them with triggers off.
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("DELETE FROM fulfillment.pack WHERE pick_id IN (SELECT id FROM fulfillment.pick WHERE order_id = ?)",
                    order);
            jdbc.update("DELETE FROM fulfillment.pick WHERE order_id = ?", order);
            jdbc.update("DELETE FROM ordering.order_line WHERE order_id = ?", order);
            jdbc.update("DELETE FROM ordering.customer_order WHERE id = ?", order);
        }));
    }

    private UUID warehouse() {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height,
                                                 version, created_at)
                VALUES (?, 'Candidate warehouse', 'ACTIVE', ?, 'Somewhere', 'M', 50, 50, 0, NOW())""",
                id, "T" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(Locale.ROOT)));
        return id;
    }

    /** An active account holding one role, assigned to a warehouse when given one. */
    private UUID staff(String role, UUID... warehouses) {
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

    private String token(UUID user, String role) {
        String value = UUID.randomUUID().toString();
        when(decoder.decode(value)).thenReturn(Jwt.withTokenValue(value).header("alg", "RS256")
                .subject(user.toString()).claim("roles", List.of(role)).build());
        return "Bearer " + value;
    }

    /**
     * A credit order of the demo customer in {@code status}, released from {@code warehouse} {@code hoursAgo} ago -
     * or, CONFIRMED, not released yet.
     */
    private UUID order(String status, UUID warehouse, int hoursAgo, int... quantities) {
        UUID order = Identifiers.newId();
        rowOrders.add(order);
        // A well-formed number: opening a task loads the order through its aggregate.
        String number = "SO-20991229-%06d".formatted(java.util.concurrent.ThreadLocalRandom.current().nextInt(1_000_000));
        Instant released = now.minus(hoursAgo, ChronoUnit.HOURS);
        boolean isReleased = !"CONFIRMED".equals(status);
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount,
                                                         currency, placed_at, version, created_at, contract_signed_at,
                                                         warehouse_id, released_at, released_by)
                    VALUES (?, ?, ?, ?, ?, 1000, 'VND', ?, 0, NOW(), CASE WHEN ?::text = 'CONFIRMED' THEN NOW() END, ?, ?, ?)""",
                    order, number, DemoData.CUSTOMER_ID, UUID.randomUUID(), status,
                    java.sql.Timestamp.from(released.minus(1, ChronoUnit.DAYS)), status, isReleased ? warehouse : null,
                    isReleased ? java.sql.Timestamp.from(released) : null, isReleased ? coordinator : null);
            for (int quantity : quantities) {
                jdbc.update("""
                        INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency)
                        VALUES (?, ?, ?, ?, 10, 'VND')""", Identifiers.newId(), order, DemoData.SKU_STOCKED, quantity);
            }
        });
        return order;
    }

    /** A print line of a confirmed design on {@code order}. */
    private void printLine(UUID order, int quantity) throws Exception {
        var design = com.stockflow.support.ConfirmedDesigns.confirmed(storage, jdbc, tx, entityManager,
                DemoData.CUSTOMER_ID);
        tx.executeWithoutResult(s -> {
            // A legacy line added to an order placed earlier: tg_order_line_frozen would refuse it, triggers are off.
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("""
                INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency, design_snapshot_id,
                                                 design_checksum)
                VALUES (?, ?, ?, ?, 10, 'VND', ?, ?)""", Identifiers.newId(), order, DemoData.SKU_STOCKED, quantity,
                design.snapshotId(), design.checksum());
        });
    }

    @Test
    @DisplayName("a legacy order still IN_PRODUCTION is not listed: nothing is printed in house any more; READY_TO_FULFILL "
            + "ones are")
    void anOrderStillInProductionIsNotListed() throws Exception {
        UUID printing = order("IN_PRODUCTION", north, 3, 2);
        printLine(printing, 5);
        UUID ready = order("READY_TO_FULFILL", north, 1, 1);

        mvc.perform(get("/api/v1/fulfillment/task-candidates?warehouseId=" + north)
                        .header("Authorization", token(managerNorth, "WAREHOUSE_MANAGER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.items[*].orderId").value(contains(ready.toString())));
    }

    @Test
    @DisplayName("review of #150: once its task is open the order leaves the list")
    void anOrderWithAnOpenTaskIsNotListed() throws Exception {
        UUID opened = order("READY_TO_FULFILL", north, 3, 2);
        UUID other = order("READY_TO_FULFILL", north, 1, 1);
        String oc = token(coordinator, "SYSTEM_ADMIN");
        String list = "/api/v1/fulfillment/task-candidates?warehouseId=" + north;

        mvc.perform(get(list).header("Authorization", oc))
                .andExpect(jsonPath("$.data.items[*].orderId").value(contains(other.toString(), opened.toString())));   // the one made last is first
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/fulfillment/tasks")
                        .header("Authorization", oc).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + opened + "\",\"assignedUserId\":\"" + pickerNorth + "\"}"))
                .andExpect(status().isCreated());
        org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject(
                "SELECT status FROM ordering.customer_order WHERE id = ?", String.class, opened)).isEqualTo("PICKING");
        mvc.perform(get(list).header("Authorization", oc))
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.items[*].orderId").value(contains(other.toString())));
    }

    @Test
    @DisplayName("07 BR-07 (WF04 G1): an order whose next delivery batch is released while it is PARTIALLY_FULFILLED "
            + "is offered for a task - not before the batch is released, not once that batch has its task")
    void anOrderWithALaterBatchReleasedIsListedUntilItsTaskIsOpen() throws Exception {
        var orders = new com.stockflow.support.ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID by = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID picker = staff("WAREHOUSE_STAFF", DemoData.WAREHOUSE_HCM);
        var sku = com.stockflow.support.CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        com.stockflow.support.CustomerSkuRows.stock(jdbc, tx, sku.sku(), 8);
        UUID orderId = orders.pay(orders.signedInBatches(customer, 2,
                com.stockflow.support.ConfirmedOrders.Line.cartons(sku, 4, 6_000))).orderId();
        orders.release(orderId, DemoData.WAREHOUSE_HCM, by);
        List<UUID> batches = jdbc.queryForList("""
                SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? ORDER BY b.seq""", UUID.class, orderId);
        String oc = token(coordinator, "SYSTEM_ADMIN");
        String list = "/api/v1/fulfillment/task-candidates?warehouseId=" + DemoData.WAREHOUSE_HCM + "&size=200";

        // Batch 1 released: the order is READY_TO_FULFILL with no task - listed, as before.
        mvc.perform(get(list).header("Authorization", oc))
                .andExpect(jsonPath("$.data.items[*].orderId").value(hasItem(orderId.toString())));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/fulfillment/tasks")
                        .header("Authorization", oc).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + orderId + "\",\"assignedUserId\":\"" + picker + "\"}"))
                .andExpect(status().isCreated());
        mvc.perform(get(list).header("Authorization", oc))
                .andExpect(jsonPath("$.data.items[*].orderId").value(not(hasItem(orderId.toString()))));

        // Batch 1 is packed and handed over in full; batch 2 is not released yet: nothing to open a task for.
        orderService.markPacked(orderId, by);
        UUID shipment = UUID.randomUUID();
        com.stockflow.support.ShipmentRows.ready(jdbc, tx, orderId, shipment);
        orderService.recordHandover(orderId, new com.stockflow.order.api.ShipmentHandover(shipment, List.of(
                new com.stockflow.order.api.ShipmentHandover.Line(
                        orderService.findById(orderId).orElseThrow().lines().getFirst().lineId(), 4)),
                Instant.now(), by));
        org.assertj.core.api.Assertions.assertThat(orders.status(orderId))
                .isEqualTo(com.stockflow.order.api.OrderStatus.PARTIALLY_FULFILLED);
        mvc.perform(get(list).header("Authorization", oc))
                .andExpect(jsonPath("$.data.items[*].orderId").value(not(hasItem(orderId.toString()))));

        // Batch 2 released, no task for it: the order is offered again (a task of its own, its batch only).
        com.stockflow.support.WithCurrentUser.call(orders.sales(), com.stockflow.common.security.DataScope.ALL,
                () -> context.getBean(com.stockflow.order.internal.service.OrderReleases.class)
                        .release(orderId, DemoData.WAREHOUSE_HCM, by));
        mvc.perform(get(list).header("Authorization", oc))
                .andExpect(jsonPath("$.data.items[*].orderId").value(hasItem(orderId.toString())));
        // ... and the manager of another warehouse does not see it.
        mvc.perform(get("/api/v1/fulfillment/task-candidates?warehouseId=" + north)
                        .header("Authorization", token(managerNorth, "WAREHOUSE_MANAGER")))
                .andExpect(jsonPath("$.data.items[*].orderId").value(not(hasItem(orderId.toString()))));

        // The task for batch 2 opens, and the order leaves the list again.
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/fulfillment/tasks")
                        .header("Authorization", oc).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + orderId + "\",\"assignedUserId\":\"" + picker + "\"}"))
                .andExpect(status().isCreated());
        org.assertj.core.api.Assertions.assertThat(jdbc.queryForList(
                "SELECT delivery_batch_id FROM fulfillment.pick WHERE order_id = ? ORDER BY created_at, id",
                UUID.class, orderId)).containsExactly(batches.get(0), batches.get(1));
        mvc.perform(get(list).header("Authorization", oc))
                .andExpect(jsonPath("$.data.items[*].orderId").value(not(hasItem(orderId.toString()))));
    }

    @Test
    @DisplayName("a warehouse manager reads the READY_TO_FULFILL orders of their warehouse, the one changed last first "
            + "(SORT-FIFO-0303: it was the oldest release first)")
    void managerSeesOwnWarehouse() throws Exception {
        UUID older = order("READY_TO_FULFILL", north, 5, 3, 4);
        UUID newer = order("READY_TO_FULFILL", north, 1, 2);
        order("PICKING", north, 8, 1);          // a task is open already
        order("CONFIRMED", north, 9, 1);        // not released yet
        order("READY_TO_FULFILL", south, 7, 1); // another warehouse
        String customerName = jdbc.queryForObject("SELECT full_name FROM customer.customer WHERE id = ?", String.class,
                DemoData.CUSTOMER_ID);
        String manager = token(managerNorth, "WAREHOUSE_MANAGER");

        for (String query : List.of("", "?warehouseId=" + north)) {
            mvc.perform(get("/api/v1/fulfillment/task-candidates" + query).header("Authorization", manager))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.totalElements").value(2))
                    .andExpect(jsonPath("$.data.items[*].orderId").value(contains(newer.toString(), older.toString())))
                    .andExpect(jsonPath("$.data.items[1].customerId").value(DemoData.CUSTOMER_ID.toString()))
                    .andExpect(jsonPath("$.data.items[1].customerName").value(customerName))
                    .andExpect(jsonPath("$.data.items[1].warehouseId").value(north.toString()))
                    .andExpect(jsonPath("$.data.items[1].lineCount").value(2))
                    .andExpect(jsonPath("$.data.items[1].totalQuantity").value(7))
                    .andExpect(jsonPath("$.data.items[1].lines", hasSize(2)))
                    .andExpect(jsonPath("$.data.items[1].lines[0].sku").value(DemoData.SKU_STOCKED))
                    .andExpect(jsonPath("$.data.items[1].lines[0].printed").value(false));
        }
        // The sales order list is the manager's too, but limited to their warehouses' orders (OrderWarehouseVisibilityHttpTest).
        mvc.perform(get("/api/v1/orders").header("Authorization", manager)).andExpect(status().isOk());
    }

    @Test
    @DisplayName("another warehouse is out of a manager's scope; an unknown one is 404; staff cannot open tasks")
    void scopeAndPermission() throws Exception {
        order("READY_TO_FULFILL", south, 2, 1);

        mvc.perform(get("/api/v1/fulfillment/task-candidates?warehouseId=" + south)
                        .header("Authorization", token(managerNorth, "WAREHOUSE_MANAGER")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/fulfillment/task-candidates?warehouseId=" + UUID.randomUUID())
                        .header("Authorization", token(coordinator, "SYSTEM_ADMIN")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("WAREHOUSE_NOT_FOUND"));
        mvc.perform(get("/api/v1/fulfillment/task-candidates")
                        .header("Authorization", token(pickerNorth, "WAREHOUSE_STAFF")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/fulfillment/task-candidates")).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("an administrator, not limited to warehouses, narrows by warehouse and pages")
    void coordinatorPages() throws Exception {
        UUID first = order("READY_TO_FULFILL", south, 6, 1);
        UUID second = order("READY_TO_FULFILL", south, 4, 1);
        UUID third = order("READY_TO_FULFILL", south, 2, 1);
        String oc = token(coordinator, "SYSTEM_ADMIN");

        mvc.perform(get("/api/v1/fulfillment/task-candidates?warehouseId=" + south + "&page=0&size=2")
                        .header("Authorization", oc))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(3))
                .andExpect(jsonPath("$.data.totalPages").value(2))
                .andExpect(jsonPath("$.data.items[*].orderId").value(contains(third.toString(), second.toString())));
        mvc.perform(get("/api/v1/fulfillment/task-candidates?warehouseId=" + south + "&page=1&size=2")
                        .header("Authorization", oc))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].orderId").value(contains(first.toString())));
        mvc.perform(get("/api/v1/fulfillment/task-candidates?warehouseId=" + south + "&size=500")
                        .header("Authorization", oc))
                .andExpect(status().isBadRequest());
    }
}
