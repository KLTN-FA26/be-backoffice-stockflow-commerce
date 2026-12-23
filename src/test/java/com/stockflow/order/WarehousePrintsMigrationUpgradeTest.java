package com.stockflow.order;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270422000400 on the real upgrade path (ADR-0023): the demo's production orders, plate sets and grants, written while
 * producers existed, read afterwards by workshop: every warehouse has one, printing every active method, so no order
 * under way is stopped; a production order is printed by its warehouse's and keeps its name once sent, a plate set is kept
 * where its goods were printed, and two live sets of a SKU that meet in one workshop become one.
 */
class WarehousePrintsMigrationUpgradeTest {

    private static final String BEFORE = "20270422000300";
    private static final String MIGRATION = "20270422000400";
    private static final String SKU = "LY-GIAY-DEMO-12OZ-CPS";

    @Test
    void whatProducersHeldIsHeldByWorkshops() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                // The demo keeps two sets of the SKU in use, one at each of its two producers.
                List<String> live = RawSql.texts(db, "SELECT s.id::text FROM ordering.plate_set s "
                        + "JOIN ordering.plate_set_sku k ON k.plate_set_id = s.id "
                        + "WHERE k.sku = ? AND s.status = 'IN_USE' ORDER BY s.made_on", SKU);
                assertThat(live).hasSize(2);
                String merged = live.getFirst();
                String kept = live.getLast();
                String waiting = notPrintedYetWith(db, merged);
                long orders = RawSql.number(db, "SELECT count(*) FROM ordering.production_order");
                long held = RawSql.number(db,
                        "SELECT count(*) FROM ordering.plate_set WHERE holder_producer_id IS NOT NULL");
                long coordinatorRole = RawSql.number(db,
                        "SELECT version FROM identity.app_role WHERE code = 'PRODUCTION_COORDINATOR'");

                assertThat(flyway(postgres, MIGRATION).migrate().migrations).extracting(m -> m.version)
                        .containsExactly(MIGRATION);

                assertThat(RawSql.number(db, "SELECT count(*) FROM ordering.production_order"))
                        .as("no production order is lost").isEqualTo(orders);
                assertThat(RawSql.number(db, "SELECT count(*) FROM ordering.production_order p "
                        + "JOIN ordering.production_order_line l ON l.production_order_id = p.id "
                        + "JOIN design.design_snapshot s ON s.id = l.design_snapshot_id "
                        + "WHERE NOT ordering.warehouse_prints(p.receiving_warehouse_id, s.print_method_code)"))
                        .as("every order under way stays where it can be printed").isZero();

                assertThat(RawSql.number(db, "SELECT count(*) FROM warehouse.warehouse w WHERE (SELECT count(*) "
                        + "FROM ordering.workshop k WHERE k.warehouse_id = w.id AND k.status = 'ACTIVE') <> 1"))
                        .as("one workshop per warehouse").isZero();
                assertThat(RawSql.number(db, "SELECT count(*) FROM ordering.production_order p JOIN ordering.workshop k "
                        + "ON k.id = p.workshop_id WHERE k.warehouse_id = p.receiving_warehouse_id AND p.workshop_name "
                        + "IS NOT DISTINCT FROM CASE WHEN p.sent_at IS NOT NULL THEN k.name END"))
                        .as("each printed at its warehouse's workshop, named once sent").isEqualTo(orders);

                assertThat(RawSql.number(db, "SELECT count(*) FROM ordering.plate_set s "
                        + "JOIN ordering.workshop k ON k.id = s.holder_workshop_id"))
                        .as("every set that had a keeper is kept by a workshop").isEqualTo(held);
                assertThat(RawSql.text(db, "SELECT status || ':' || retired_kind FROM ordering.plate_set "
                        + "WHERE id = ?::uuid", merged)).as("the set made earlier").isEqualTo("RETIRED:REPLACED");
                assertThat(RawSql.text(db, "SELECT status FROM ordering.plate_set WHERE id = ?::uuid", kept))
                        .as("the set made later").isEqualTo("IN_USE");
                assertThat(RawSql.text(db, "SELECT plate_set_id::text FROM ordering.production_order_line "
                        + "WHERE id = ?::uuid", waiting)).as("a line not printed yet uses the set kept").isEqualTo(kept);
                assertThat(RawSql.number(db, "SELECT count(*) FROM ordering.production_order_line "
                        + "WHERE plate_set_id = ?::uuid", merged)).as("what was printed keeps its set")
                        .isEqualTo(1);

                assertThat(RawSql.texts(db, "SELECT r.code || ' ' || p.code FROM identity.role_permission rp "
                        + "JOIN identity.app_role r ON r.id = rp.role_id JOIN identity.permission p "
                        + "ON p.id = rp.permission_id WHERE p.resource = 'workshops' "
                        + "OR p.code LIKE 'sales-producers%' ORDER BY 1"))
                        .containsExactly("PRODUCTION_COORDINATOR workshops:CREATE",
                                "PRODUCTION_COORDINATOR workshops:READ", "PRODUCTION_COORDINATOR workshops:UPDATE",
                                "SALES_MANAGER workshops:READ", "SYSTEM_ADMIN workshops:CREATE",
                                "SYSTEM_ADMIN workshops:READ", "SYSTEM_ADMIN workshops:UPDATE",
                                "WAREHOUSE_MANAGER workshops:READ");
                assertThat(RawSql.number(db,
                        "SELECT version FROM identity.app_role WHERE code = 'PRODUCTION_COORDINATOR'"))
                        .as("the role's cached grants are stale").isGreaterThan(coordinatorRole);
            }
        }
    }

    /**
     * The set made earlier prints a second SKU too, and another set completes the later one's plates: retiring the
     * earlier would leave the second SKU with no plates, so it is kept and the completing set moves onto it.
     */
    @Test
    void aSharedPlateSetIsKeptAndTheSetsBuiltOnTheOtherFollow() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                List<String> live = RawSql.texts(db, "SELECT s.id::text FROM ordering.plate_set s "
                        + "JOIN ordering.plate_set_sku k ON k.plate_set_id = s.id "
                        + "WHERE k.sku = ? AND s.status = 'IN_USE' ORDER BY s.made_on", SKU);
                String shared = live.getFirst();
                String single = live.getLast();
                String partial = RawSql.text(db, "SELECT gen_random_uuid()::text");
                RawSql.update(db, "SET session_replication_role = replica");
                RawSql.update(db, "INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku) "
                        + "SELECT ?::uuid, gen_random_uuid(), 'SHARED-SKU'", shared);
                RawSql.update(db, "INSERT INTO ordering.plate_set SELECT (jsonb_populate_record(s, jsonb_build_object("
                        + "'id', ?::text, 'cause', 'PARTIAL', 'base_set_id', s.id, 'based_on_set_id', NULL, "
                        + "'company_borne', false, 'fee_state', 'NONE', 'fee_order_id', NULL, "
                        + "'cost', 100000, 'entered_by', (SELECT id FROM identity.app_user LIMIT 1), "
                        + "'origin_snapshot_id', (SELECT id FROM design.design_snapshot LIMIT 1)))).* "
                        + "FROM ordering.plate_set s WHERE s.id = ?::uuid", partial, single);
                RawSql.update(db, "INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku) "
                        + "SELECT ?::uuid, gen_random_uuid(), 'CHILD-SKU'", partial);
                RawSql.update(db, "SET session_replication_role = origin");

                flyway(postgres, MIGRATION).migrate();

                assertThat(RawSql.texts(db, "SELECT status FROM ordering.plate_set WHERE id IN (?::uuid, ?::uuid) "
                        + "ORDER BY id = ?::uuid DESC", shared, single, shared)).containsExactly("IN_USE", "RETIRED");
                assertThat(RawSql.text(db, "SELECT base_set_id::text FROM ordering.plate_set WHERE id = ?::uuid",
                        partial)).isEqualTo(shared);
            }
        }
    }

    /**
     * Sets sharing only some of their SKUs, in a chain at one workshop: {@code earlier} {SKU, A}, {@code later} {SKU, B},
     * {@code largest} {B, C, D}. None prints all that another does, so none is retired: each shared SKU stays with one.
     */
    @Test
    void setsSharingOnlySomeSkusAreAllKeptAndEverySkuKeepsPlates() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                List<String> live = RawSql.texts(db, "SELECT s.id::text FROM ordering.plate_set s "
                        + "JOIN ordering.plate_set_sku k ON k.plate_set_id = s.id "
                        + "WHERE k.sku = ? AND s.status = 'IN_USE' ORDER BY s.made_on", SKU);
                String earlier = live.getFirst();
                String later = live.getLast();
                String largest = RawSql.text(db, "SELECT gen_random_uuid()::text");
                String waiting = notPrintedYetWith(db, earlier);
                RawSql.update(db, "SET session_replication_role = replica");
                RawSql.update(db, "INSERT INTO ordering.plate_set SELECT (jsonb_populate_record(s, "
                        + "jsonb_build_object('id', ?::text))).* FROM ordering.plate_set s WHERE s.id = ?::uuid",
                        largest, later);
                RawSql.update(db, "INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku) "
                        + "SELECT v.id::uuid, gen_random_uuid(), v.sku FROM (VALUES (?, 'SKU-A'), (?, 'SKU-B'), "
                        + "(?, 'SKU-B'), (?, 'SKU-C'), (?, 'SKU-D')) v(id, sku)",
                        earlier, later, largest, largest, largest);
                RawSql.update(db, "SET session_replication_role = origin");

                flyway(postgres, MIGRATION).migrate();

                assertThat(RawSql.texts(db, "SELECT k.sku || ' ' || CASE s.id WHEN ?::uuid THEN 'earlier' "
                        + "WHEN ?::uuid THEN 'later' WHEN ?::uuid THEN 'largest' END FROM ordering.plate_set s "
                        + "JOIN ordering.plate_set_sku k ON k.plate_set_id = s.id WHERE s.status = 'IN_USE' "
                        + "AND s.id IN (?::uuid, ?::uuid, ?::uuid)", earlier, later, largest, earlier, later, largest))
                        .as("one live set per SKU, and none left without")
                        .containsExactlyInAnyOrder(SKU + " later", "SKU-A earlier", "SKU-B largest", "SKU-C largest",
                                "SKU-D largest");
                assertThat(RawSql.text(db, "SELECT plate_set_id::text FROM ordering.production_order_line "
                        + "WHERE id = ?::uuid", waiting)).as("a line not printed yet follows its SKU").isEqualTo(later);
            }
        }
    }

    /** One production order of {@link #SKU} put back to before its printing, with the triggers off, on {@code set}. */
    private static String notPrintedYetWith(Connection db, String set) throws Exception {
        String line = RawSql.text(db, "SELECT l.id::text FROM ordering.production_order_line l "
                + "JOIN ordering.production_order p ON p.id = l.production_order_id "
                + "WHERE l.sku = ? AND p.status = 'IN_PRODUCTION'", SKU);
        RawSql.update(db, "SET session_replication_role = replica");
        RawSql.update(db, "UPDATE ordering.production_order SET status = 'ACCEPTED', production_started_at = NULL "
                + "WHERE id = (SELECT production_order_id FROM ordering.production_order_line WHERE id = ?::uuid)", line);
        RawSql.update(db, "UPDATE ordering.production_order_line SET plate_set_id = ?::uuid "
                + "WHERE id = ?::uuid OR id = (SELECT l.id FROM ordering.production_order_line l "
                + "JOIN ordering.production_order p ON p.id = l.production_order_id WHERE l.sku = ? "
                + "AND p.status = 'RECEIVED' ORDER BY p.code LIMIT 1)", set, line, SKU);
        RawSql.update(db, "SET session_replication_role = origin");
        return line;
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration", "classpath:db/demo")
                .target(target)
                .load();
    }
}
