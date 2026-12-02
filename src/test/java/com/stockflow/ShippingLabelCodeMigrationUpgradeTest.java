package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The shipping-label migrations V20270207000100 to V20270207000600 on the real upgrade path (owner decisions LC-CU-b,
 * LC-HUY, LC-SAUXEP, 2026-12-02). Cartons labelled the old way - the label carried the LPN, nothing was scanned against
 * it - sit in a waiting shipment, in none, on a load still LOADING, or in a shipment handed over. They must pass the new
 * rules as they are (no error), the ones not handed over are flagged {@code legacy_label} (their label is printed again),
 * the handed-over one is not, and an order with a carton on a load already is locked ({@code loading_started_at}) while
 * a packed order not loaded yet may be cancelled (the new PACKED to CANCELLED edge).
 *
 * <p>The rows are written with triggers off: what is tested is the migration on rows the old rules accepted.</p>
 */
class ShippingLabelCodeMigrationUpgradeTest {

    private static final String BEFORE = "20270205000100";
    private static final String MIGRATION = "20270207000600";
    private static final String WAREHOUSE = "00000000-0000-4000-8000-0000000e1c01";
    private static final String LOADING_ORDER = "00000000-0000-4000-8000-0000000e1a01";
    private static final String WAITING_ORDER = "00000000-0000-4000-8000-0000000e1a02";
    private static final String GONE_ORDER = "00000000-0000-4000-8000-0000000e1a03";
    private static final String UNCHECKED_ORDER = "00000000-0000-4000-8000-0000000e1a04";
    private static final String WORKER = "00000000-0000-4000-8000-0000000e1b01";
    private static final String LOAD = "00000000-0000-4000-8000-0000000e1d01";

    @Test
    void oldStyleLabelledCartonsUpgradeWithoutError() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);

                var result = flyway(postgres, MIGRATION).migrate();
                // Only this change's own range: other branches' migrations merged below it may also run between the two targets.
                assertThat(result.migrations).extracting(m -> m.version.toString()).filteredOn(v -> v.startsWith("20270207"))
                        .containsExactly("20270207000100",
                        "20270207000200", "20270207000300", "20270207000400", "20270207000500", "20270207000600");

                assertThat(RawSql.texts(db, "SELECT lpn || ':' || legacy_label FROM fulfillment.package "
                        + "WHERE lpn LIKE 'LPN-UPG-%' ORDER BY lpn")).containsExactly(
                        "LPN-UPG-1:true",   // LABELED, in a shipment waiting on a load still LOADING
                        "LPN-UPG-2:true",   // LABELED, in no shipment
                        "LPN-UPG-3:false",  // LABELED, in a shipment handed over: history
                        "LPN-UPG-4:false"); // TO_CHECK: no label yet
                assertThat(RawSql.texts(db, "SELECT order_number || ':' || (loading_started_at IS NOT NULL) "
                        + "FROM ordering.customer_order WHERE order_number LIKE 'SO-UPG-L%' ORDER BY order_number"))
                        .as("an order with a carton on a load is locked from its first scan; the others are not")
                        .containsExactly("SO-UPG-L1:true", "SO-UPG-L2:false", "SO-UPG-L3:true", "SO-UPG-L4:false");
                assertThat(RawSql.number(db, "SELECT count(*) FROM ordering.order_status_transition "
                        + "WHERE from_status = 'PACKED' AND to_status = 'CANCELLED'")).isEqualTo(1);
                // The rows still pass every rule of the new schema.
                assertThat(RawSql.texts(db, "SELECT conname || ':' || convalidated FROM pg_constraint WHERE conname IN "
                        + "('ck_package_label_verified', 'ck_package_label_measured') ORDER BY conname"))
                        .containsExactly("ck_package_label_measured:true", "ck_package_label_verified:true");
                assertThat(RawSql.update(db, "UPDATE fulfillment.package SET legacy_label = false WHERE lpn = 'LPN-UPG-1'"))
                        .as("printing its label again clears the flag").isEqualTo(1);
            }
        }
    }

    private static void seed(Connection db) throws SQLException {
        RawSql.update(db, "SET session_replication_role = replica");
        String order = "INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount, "
                + "currency, placed_at, created_at) VALUES (?::uuid, ?, gen_random_uuid(), gen_random_uuid(), 'PACKED', 1000000, 'VND', "
                + "NOW(), NOW())";
        RawSql.update(db, "INSERT INTO identity.app_user (id, username, email, status, created_at) VALUES (?::uuid, "
                + "'upg.label', 'upg.label@example.test', 'ACTIVE', NOW())", WORKER);
        RawSql.update(db, order, LOADING_ORDER, "SO-UPG-L1");
        RawSql.update(db, order, WAITING_ORDER, "SO-UPG-L2");
        RawSql.update(db, order, GONE_ORDER, "SO-UPG-L3");
        RawSql.update(db, order, UNCHECKED_ORDER, "SO-UPG-L4");
        RawSql.update(db, "INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, status, carrier_id, "
                + "load_plan_vehicle_id, booked_at, loading_started_at) VALUES (?::uuid, 'LOAD-UPG-1', gen_random_uuid(), ?::uuid, 'LOADING', "
                + "gen_random_uuid(), gen_random_uuid(), NOW(), NOW())", LOAD, WAREHOUSE);
        carton(db, "1", LOADING_ORDER, "SO-UPG-L1", "LABELED", "READY_TO_DISPATCH", true);
        carton(db, "2", WAITING_ORDER, "SO-UPG-L2", "LABELED", null, false);
        carton(db, "3", GONE_ORDER, "SO-UPG-L3", "LABELED", "HANDED_OVER", true);
        carton(db, "4", UNCHECKED_ORDER, "SO-UPG-L4", "TO_CHECK", null, false);
        RawSql.update(db, "SET session_replication_role = origin");
    }

    /** One pick, pack and carton of an order; in a shipment of {@code shipmentStatus} when it is named, on the load when asked. */
    private static void carton(Connection db, String n, String orderId, String orderNumber, String status,
                               String shipmentStatus, boolean onLoad) throws SQLException {
        String pick = "00000000-0000-4000-8000-0000000e2a0" + n;
        String pack = "00000000-0000-4000-8000-0000000e2b0" + n;
        String pkg = "00000000-0000-4000-8000-0000000e2c0" + n;
        String shipment = "00000000-0000-4000-8000-0000000e2d0" + n;
        RawSql.update(db, "INSERT INTO fulfillment.pick (id, order_id, order_number, warehouse_id, status, created_at) "
                + "VALUES (?::uuid, ?::uuid, ?, ?::uuid, 'PICKED', NOW())", pick, orderId, orderNumber, WAREHOUSE);
        RawSql.update(db, "INSERT INTO fulfillment.pack (id, pick_id, status, created_at, started_at, started_by, packed_at, packed_by) VALUES (?::uuid, ?::uuid, "
                + "'COMPLETED', NOW(), NOW(), gen_random_uuid(), NOW(), gen_random_uuid())", pack, pick);
        if (shipmentStatus != null) {
            boolean left = !"READY_TO_DISPATCH".equals(shipmentStatus);
            RawSql.update(db, "INSERT INTO fulfillment.shipment (id, pack_id, order_id, status, created_at, code, "
                    + "warehouse_id, ready_at, handed_over_at, whole_order_handover) VALUES (?::uuid, ?::uuid, ?::uuid, "
                    + "?, NOW(), ?, ?::uuid, NOW(), " + (left ? "NOW()" : "NULL") + ", " + left + ")",
                    shipment, pack, orderId, shipmentStatus, orderNumber + "-S" + n, WAREHOUSE);
        }
        boolean labelled = "LABELED".equals(status);
        RawSql.update(db, "INSERT INTO fulfillment.package (id, pack_id, package_no, label_code, pick_line_id, lpn, "
                + "status, checked_at, checked_by, labeled_at, labeled_by, label_version, weight_kg, length_cm, "
                + "width_cm, height_cm, dim_weight_kg, shipment_id) VALUES (?::uuid, ?::uuid, ?, ?, "
                + "gen_random_uuid(), ?, ?, " + (labelled ? "NOW(), '" + WORKER + "'::uuid, NOW(), '" + WORKER + "'::uuid, 1, "
                + "5, 30, 20, 20, 5" : "NULL, NULL, NULL, NULL, 0, NULL, NULL, NULL, NULL, NULL") + ", "
                + (shipmentStatus == null ? "NULL" : "?::uuid") + ")",
                shipmentStatus == null ? new Object[] {pkg, pack, Integer.parseInt(n), orderNumber + "-C" + n,
                        "LPN-UPG-" + n, status}
                        : new Object[] {pkg, pack, Integer.parseInt(n), orderNumber + "-C" + n, "LPN-UPG-" + n, status,
                        shipment});
        if (onLoad) {
            RawSql.update(db, "INSERT INTO fulfillment.dispatch_load_package (id, load_id, package_id, shipment_id, "
                    + "scan_id, loaded_at, loaded_by) VALUES (gen_random_uuid(), ?::uuid, ?::uuid, ?::uuid, "
                    + "gen_random_uuid(), NOW(), gen_random_uuid())", LOAD, pkg, shipment);
        }
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration").target(target).load();
    }
}
