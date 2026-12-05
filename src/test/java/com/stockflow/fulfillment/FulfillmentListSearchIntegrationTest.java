package com.stockflow.fulfillment;

import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.fulfillment.api.FulfillmentService;
import com.stockflow.fulfillment.api.FulfillmentTaskQuery;
import com.stockflow.fulfillment.internal.service.CartonChecks;
import com.stockflow.fulfillment.internal.service.FulfillmentPermissions;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The search box of the two station lists - Lấy hàng ({@code GET /fulfillment/tasks?search=}) and Kiểm thùng
 * ({@code GET /fulfillment/packing-queue?search=}) - against a real PostgreSQL: a part of the task number, of the order
 * number or of a carton's LPN finds the task in any case, the status and the warehouse still narrow it, a blank term
 * narrows nothing, and the % and _ of a term are not wildcards. The rows are written directly, in a warehouse of their
 * own: how a task comes to be picked is the picking's tests', not the search's.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
class FulfillmentListSearchIntegrationTest {

    @Autowired FulfillmentService tasks;
    @Autowired CartonChecks queue;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    private UUID warehouse;
    private final List<UUID> orders = new ArrayList<>();
    private final Instant base = Instant.now().minus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    private final String stamp = String.valueOf(10_000 + (int) (Math.random() * 89_000));

    /** The three tasks the tests look for, by what each is known by. */
    private Seeded a;
    private Seeded b;
    private Seeded c;

    private record Seeded(UUID taskId, String taskNumber, String orderNumber, String pickLpn, String cartonLpn,
                          String labelCode) { }

    @BeforeEach
    void aWarehouseWithThreePickedTasks() {
        warehouse = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height,
                                                 version, created_at)
                VALUES (?, 'List search', 'ACTIVE', ?, 'Somewhere', 'M', 50, 50, 0, NOW())""",
                warehouse, "S" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(Locale.ROOT)));
        a = picked(1, "PICKED");
        b = picked(2, "PICKED");
        c = picked(3, "PENDING");
    }

    @AfterEach
    void cleanUp() {
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            for (UUID order : orders) {
                jdbc.update("DELETE FROM fulfillment.package WHERE pack_id IN (SELECT id FROM fulfillment.pack WHERE "
                        + "pick_id IN (SELECT id FROM fulfillment.pick WHERE order_id = ?))", order);
                jdbc.update("DELETE FROM fulfillment.pick_line WHERE pick_id IN (SELECT id FROM fulfillment.pick "
                        + "WHERE order_id = ?)", order);
                jdbc.update("DELETE FROM fulfillment.pack WHERE pick_id IN (SELECT id FROM fulfillment.pick "
                        + "WHERE order_id = ?)", order);
                jdbc.update("DELETE FROM fulfillment.pick WHERE order_id = ?", order);
                jdbc.update("DELETE FROM ordering.order_line WHERE order_id = ?", order);
                jdbc.update("DELETE FROM ordering.customer_order WHERE id = ?", order);
            }
            jdbc.update("DELETE FROM warehouse.warehouse WHERE id = ?", warehouse);
        });
    }

    /** A task of a new order in the test warehouse, with one pick line and one carton of the check; its order is workable. */
    private Seeded picked(int n, String pickStatus) {
        UUID order = Identifiers.newId();
        orders.add(order);
        UUID pick = Identifiers.newId();
        UUID orderLine = Identifiers.newId();
        UUID line = Identifiers.newId();
        UUID pack = Identifiers.newId();
        UUID carton = Identifiers.newId();
        String orderNumber = "SO-20991231-%s%d".formatted(stamp, n);
        String taskNumber = "PK-20991231-%s%d".formatted(stamp, n);
        String pickLpn = "LPN-ST%s%dP".formatted(stamp, n);
        String cartonLpn = "LPN-ST%s%dK".formatted(stamp, n);
        String labelCode = "SF-ST%s%dL".formatted(stamp, n);
        Instant at = base.plus(n, ChronoUnit.HOURS);
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount,
                                                         currency, placed_at, version, created_at, contract_signed_at)
                    VALUES (?, ?, ?, ?, 'PICKING', 1000, 'VND', NOW(), 0, NOW(), NOW())""", order,
                    orderNumber, DemoData.CUSTOMER_ID, UUID.randomUUID());
            jdbc.update("INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency) "
                    + "VALUES (?, ?, 'LY-GIAY-DEMO-12OZ-XANH', 1, 10, 'VND')", orderLine, order);
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("""
                    INSERT INTO fulfillment.pick (id, order_id, order_number, task_number, warehouse_id, status,
                                                  created_at, picked_at, last_modified_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""", pick, order, orderNumber, taskNumber, warehouse, pickStatus,
                    Timestamp.from(at.minus(1, ChronoUnit.HOURS)), "PICKED".equals(pickStatus) ? Timestamp.from(at)
                            : null, Timestamp.from(at));
            jdbc.update("""
                    INSERT INTO fulfillment.pick_line (id, pick_id, order_line_id, sku, location_code, lot_number,
                        sequence_no, allocated_qty, picked_qty, status, lpn, whole_carton, created_at, last_modified_at)
                    VALUES (?, ?, ?, 'LY-GIAY-DEMO-12OZ-XANH', 'HCM-A01-1-A', 'L1', 1, 1, 0, 'OPEN', ?, TRUE, ?, ?)""",
                    line, pick, orderLine, pickLpn, Timestamp.from(at), Timestamp.from(at));
            jdbc.update("""
                    INSERT INTO fulfillment.pack (id, pick_id, status, version, created_at, last_modified_at)
                    VALUES (?, ?, 'PENDING', 0, ?, ?)""", pack, pick, Timestamp.from(at), Timestamp.from(at));
            jdbc.update("""
                    INSERT INTO fulfillment.package (id, pack_id, package_no, label_code, status, pick_line_id, lpn,
                                                     created_at)
                    VALUES (?, ?, 1, ?, 'TO_CHECK', ?, ?, ?)""", carton, pack, labelCode, line, cartonLpn,
                    Timestamp.from(at));
            jdbc.execute("SET LOCAL session_replication_role = origin");
        });
        return new Seeded(pick, taskNumber, orderNumber, pickLpn, cartonLpn, labelCode);
    }

    private static CurrentUser overseer() {
        return TestUsers.builder().role(Role.WAREHOUSE_MANAGER).scope(DataScope.ALL)
                .can(FulfillmentPermissions.TASK_OVERSIGHT, Action.READ)
                .can(FulfillmentPermissions.PICK_LISTS, Action.READ).build();
    }

    private List<UUID> taskList(String status, String search) {
        return WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, () -> tasks.listTasks(overseer(),
                new FulfillmentTaskQuery(status, warehouse, null, null, search, 0, 50))).items().stream()
                .map(task -> task.taskId()).toList();
    }

    private List<UUID> queueList(String status, String search) {
        return WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, () -> queue.queue(warehouse, status, search, 0,
                50, overseer())).items().stream().map(CartonChecks.QueueRow::taskId).toList();
    }

    @Test
    @DisplayName("Lấy hàng: a part of the task number, the order number or a picked carton's LPN finds the task, in any case")
    void pickingListFindsATask() {
        assertThat(taskList(null, null)).containsExactlyInAnyOrder(a.taskId(), b.taskId(), c.taskId());
        assertThat(taskList(null, a.taskNumber())).containsExactly(a.taskId());
        assertThat(taskList(null, b.orderNumber().toLowerCase(Locale.ROOT))).containsExactly(b.taskId());
        assertThat(taskList(null, "  " + c.pickLpn().toLowerCase(Locale.ROOT) + " ")).containsExactly(c.taskId());
        assertThat(taskList(null, "pk-20991231-" + stamp)).containsExactlyInAnyOrder(a.taskId(), b.taskId(), c.taskId());
        assertThat(taskList(null, "no-such-task")).isEmpty();
        assertThat(taskList(null, "   ")).hasSize(3);
    }

    @Test
    @DisplayName("Lấy hàng: the search comes with the status filter, not instead of it; % and _ are not wildcards")
    void pickingListSearchKeepsTheOtherFilters() {
        assertThat(taskList("PICKED", "pk-20991231-" + stamp)).containsExactlyInAnyOrder(a.taskId(), b.taskId());
        assertThat(taskList("PENDING", a.taskNumber())).isEmpty();
        assertThat(taskList(null, "%")).isEmpty();
        assertThat(taskList(null, "PK-20991231-_" + stamp.substring(1))).isEmpty();
    }

    @Test
    @DisplayName("Kiểm thùng: a part of the task number, the order number, a carton's LPN or label code finds the check")
    void checkQueueFindsATask() {
        assertThat(queueList("ALL", null)).containsExactlyInAnyOrder(a.taskId(), b.taskId());
        assertThat(queueList("ALL", a.taskNumber())).containsExactly(a.taskId());
        assertThat(queueList("ALL", b.orderNumber().toLowerCase(Locale.ROOT))).containsExactly(b.taskId());
        assertThat(queueList("ALL", a.cartonLpn().toLowerCase(Locale.ROOT))).containsExactly(a.taskId());
        assertThat(queueList("ALL", b.labelCode())).containsExactly(b.taskId());
        assertThat(queueList("ALL", "SF-ST" + stamp)).containsExactlyInAnyOrder(a.taskId(), b.taskId());
        assertThat(queueList("ALL", "no-such-task")).isEmpty();
        assertThat(queueList("ALL", "  ")).hasSize(2);
    }

    @Test
    @DisplayName("Kiểm thùng: a pending task that is not picked yet is not in the queue, found or not; the status still narrows")
    void checkQueueSearchKeepsTheOtherFilters() {
        assertThat(queueList("ALL", c.taskNumber())).isEmpty();
        assertThat(queueList("COMPLETED", a.taskNumber())).isEmpty();
        assertThat(queueList("PENDING", a.taskNumber())).containsExactly(a.taskId());
        assertThat(queueList("ALL", "%")).isEmpty();
    }

    @Test
    @DisplayName("Kiểm thùng: a removed carton's LPN no longer names its order")
    void removedCartonIsNotSearched() {
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("""
                    UPDATE fulfillment.package SET status = 'REMOVED', removed_at = NOW(), removal_reason = 'DAMAGED',
                           removed_by = ? WHERE lpn = ?""", UUID.randomUUID(), a.cartonLpn());
        });
        assertThat(queueList("ALL", a.cartonLpn())).isEmpty();
        assertThat(queueList("ALL", a.taskNumber())).containsExactly(a.taskId());
    }
}
