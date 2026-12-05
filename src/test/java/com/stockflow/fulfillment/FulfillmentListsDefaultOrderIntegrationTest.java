package com.stockflow.fulfillment;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.fulfillment.api.FulfillmentService;
import com.stockflow.fulfillment.api.FulfillmentTaskQuery;
import com.stockflow.fulfillment.internal.service.CartonChecks;
import com.stockflow.fulfillment.internal.service.Carriers;
import com.stockflow.fulfillment.internal.service.VehicleTypes;
import com.stockflow.fulfillment.internal.service.FulfillmentPermissions;
import com.stockflow.fulfillment.internal.service.Dispatching;
import com.stockflow.fulfillment.internal.service.LoadPlans;
import com.stockflow.fulfillment.internal.service.Shipments;
import com.stockflow.fulfillment.internal.service.WaybillImports;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RowClones;
import com.stockflow.support.UpdatedOrderProbe;
import com.stockflow.support.SqlLog;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

/**
 * Owner decision SORT-COL-0303 for the fulfillment lists: tasks, loads, load plans, shipments, waybill imports and the
 * packing queue (SORT-FIFO-0303: it was the oldest pick first) come by the one changed last. The {@code ORDER BY} each
 * sends to the database is read ({@link SqlLog}). The pick lines and the route of a task keep their walking order, a
 * load's cartons their sequence: a route is the point of those lists.
 *
 * <p>A shipment queue worked from its head - {@code oldestFirst} - is a sort the caller asks for, and wins.</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class FulfillmentListsDefaultOrderIntegrationTest {

    @Autowired FulfillmentService tasks;
    @Autowired Dispatching loads;
    @Autowired LoadPlans loadPlans;
    @Autowired Shipments shipments;
    @Autowired WaybillImports waybillImports;
    @Autowired CartonChecks packingQueue;
    @Autowired Carriers carriers;
    @Autowired VehicleTypes vehicleTypes;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    /** A warehouse manager over every warehouse: sees every task. */
    private static CurrentUser overseer() {
        return TestUsers.builder().role(Role.WAREHOUSE_MANAGER).scope(DataScope.ALL)
                .can(FulfillmentPermissions.TASK_OVERSIGHT, Action.READ)
                .can(FulfillmentPermissions.PICK_LISTS, Action.READ).build();
    }

    private static void asAdmin(Runnable call) {
        WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, call);
    }

    @Test
    @DisplayName("GET /fulfillment/tasks, /loads, /load-plans, /waybill-imports: changed last first")
    void lists() {
        SqlLog.assertUpdatedFirst("fulfillment.pick", () -> asAdmin(() -> tasks.listTasks(overseer(),
                new FulfillmentTaskQuery(null, null, null, 0, 20))));
        SqlLog.assertUpdatedFirst("fulfillment.dispatch_load", () -> asAdmin(() -> loads.list(null, null, null, null, 0,
                20)));
        SqlLog.assertUpdatedFirst("fulfillment.load_plan", () -> asAdmin(() -> loadPlans.list(null, null, null, 0, 20)));
        SqlLog.assertUpdatedFirst("fulfillment.waybill_import", () -> asAdmin(() -> waybillImports.list(0, 20,
                overseer())));
    }

    @Test
    @DisplayName("GET /fulfillment/tasks of a picker (only the tasks assigned to them) or filtered to one assignee: "
            + "changed last first")
    void tasksAssignedToMe() {
        CurrentUser picker = TestUsers.builder().role(Role.WAREHOUSE_STAFF).scope(DataScope.ALL)
                .can(FulfillmentPermissions.PICK_LISTS, Action.READ).build();
        SqlLog.assertUpdatedFirst("fulfillment.pick", () -> asAdmin(() -> tasks.listTasks(picker,
                new FulfillmentTaskQuery(null, null, null, 0, 20))));
        SqlLog.assertUpdatedFirst("fulfillment.pick", () -> asAdmin(() -> tasks.listTasks(overseer(),
                new FulfillmentTaskQuery(null, null, picker.userId(), null, null, 0, 20))));
    }

    @Test
    @DisplayName("GET /shipments: changed last first; oldestFirst, a queue worked from its head, asks for readyAt ascending")
    void shipmentList() {
        SqlLog.assertUpdatedFirst("fulfillment.shipment", () -> asAdmin(() -> shipments.list(null, null, null, null,
                null, 0, 20, false)));
        SqlLog.assertOrder("fulfillment.shipment", () -> asAdmin(() -> shipments.list(null, null, null, null, null, 0, 20,
                true)), SqlLog.ascendingBy("ready_at"));
    }

    @Test
    @DisplayName("GET /packing-queue: changed last first, whatever the status asked for (none, QUEUED, ALL, one status)")
    void packingQueueList() {
        for (String status : new String[] {null, "QUEUED", "ALL", "COMPLETED"}) {
            SqlLog.assertUpdatedFirst("fulfillment.pick", () -> asAdmin(() -> packingQueue.queue(null, status, 0, 20,
                    overseer())));
        }
    }

    @Test
    @DisplayName("shipments: the one changed last first, a never-modified one by its creation, a tie by id; the queue asked "
            + "from its head (oldestFirst) wins")
    void shipmentOrder() {
        UUID template = jdbc.queryForObject("SELECT id FROM fulfillment.shipment ORDER BY id LIMIT 1", UUID.class);
        var ids = RowClones.five(jdbc, tx, "fulfillment.shipment", template);
        var five = UpdatedOrderProbe.arrange(jdbc, tx, "fulfillment.shipment", ids);
        try {
            java.util.function.Function<Boolean, List<UUID>> listed = oldestFirst -> {
                List<UUID> found = new java.util.ArrayList<>();
                for (int page = 0; ; page++) {
                    final int number = page;
                    var items = WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, () -> shipments.list(null, null,
                            null, null, null, number, 200, oldestFirst)).items();
                    if (items.isEmpty()) {
                        return found;
                    }
                    items.forEach(row -> found.add(row.shipmentId()));
                }
            };
            UpdatedOrderProbe.assertDefault(five, listed.apply(false));
            UpdatedOrderProbe.assertSortedByIdWhenKeyIsShared(five, listed.apply(true), true);
        } finally {
            RowClones.delete(jdbc, tx, "fulfillment.shipment", ids);
        }
    }

    @Test
    @DisplayName("GET /fulfillment/carriers and /vehicle-types (catalogs, SORT-DM-0303): changed last first; a picker asks "
            + "for name,asc")
    void catalogs() {
        SqlLog.assertUpdatedFirst("fulfillment.carrier", () -> asAdmin(() -> carriers.list(null, null, 0, 20)));
        SqlLog.assertOrder("fulfillment.carrier", () -> asAdmin(() -> carriers.list(null, null, 0, 20, "name,asc")),
                SqlLog.ascendingBy("name"));
        SqlLog.assertUpdatedFirst("fulfillment.vehicle_type", () -> asAdmin(() -> vehicleTypes.list(null, null, 0, 20)));
        SqlLog.assertOrder("fulfillment.vehicle_type", () -> asAdmin(() -> vehicleTypes.list(null, null, 0, 20,
                "name,asc")), SqlLog.ascendingBy("name"));
    }
}
