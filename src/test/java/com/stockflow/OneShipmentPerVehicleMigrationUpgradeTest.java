package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270329000500 on the real upgrade path (kltn-docs 09 §4.2 step 5, BR-15, BR-56; owner decision XR-7, 11/12/2026):
 * two CONFIRMED plans each spreading one shipment's four cartons over two vehicles - one with both trips still PLANNED,
 * one whose first trip already left (the LP-3 model of before). Afterwards: the waiting plan's shipment keeps vehicle
 * 1's cartons and a new READY_TO_DISPATCH shipment of the same order and check session (code -S2, its timeline row)
 * takes vehicle 2's, with the plan's members, the cartons and vehicle 2's trip following it; the plan already on its
 * way keeps the LP-3 model (shipments_span_vehicles), its shipment untouched. Then the rules: a shipment on a second
 * live trip is refused - except within a plan kept on the LP-3 model -, a held carton changes shipment only with its
 * plan member, and the LP-3 flag is never changed.
 */
class OneShipmentPerVehicleMigrationUpgradeTest {

    private static final String BEFORE = "20270329000400";
    private static final String LAST = "20270329000500";
    private static final String HCM = "md5('demo:wh:HCM')::uuid";
    private static final String EDITOR = "md5('demo:user:editor')::uuid";

    /** A fixed id of the test: {@code kind} a letter, {@code n} 1 to 9. */
    private static String id(char kind, int n) {
        return "00000000-0000-4000-8000-00000000" + kind + "00" + n;
    }

    private static final String WAITING = id('a', 1);
    private static final String ON_ITS_WAY = id('a', 2);

    @Test
    void aWaitingPlanIsSplitPerVehicleAndAPlanOnItsWayKeepsLp3() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);

                var result = flyway(postgres, LAST).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly("20270329000500");

                // The waiting plan: its shipment keeps vehicle 1's two cartons.
                String kept = id('b', 1);
                assertThat(RawSql.number(db, "SELECT package_count FROM fulfillment.shipment WHERE id = ?::uuid",
                        kept)).isEqualTo(2);
                String split = RawSql.text(db, "SELECT id::text FROM fulfillment.shipment WHERE code = 'SO-UP-1-S2'");
                assertThat(split).as("vehicle 2's cartons are a shipment of their own").isNotNull();
                assertThat(RawSql.text(db, "SELECT status || '|' || package_count || '|' || partial || '|' "
                        + "|| (order_id = (SELECT order_id FROM fulfillment.shipment WHERE id = ?::uuid)) || '|' "
                        + "|| (pack_id = (SELECT pack_id FROM fulfillment.shipment WHERE id = ?::uuid)) || '|' "
                        + "|| (warehouse_id = " + HCM + ") FROM fulfillment.shipment WHERE id = ?::uuid", kept, kept,
                        split)).isEqualTo("READY_TO_DISPATCH|2|true|true|true|true");
                assertThat(RawSql.text(db, "SELECT partial_note FROM fulfillment.shipment WHERE id = ?::uuid", split))
                        .contains("SO-UP-1-S1").contains("LP-UP-1");
                assertThat(RawSql.number(db, "SELECT count(*) FROM fulfillment.shipment_event WHERE shipment_id = "
                        + "?::uuid AND status = 'READY_TO_DISPATCH'", split)).isEqualTo(1);
                // The cartons, the plan's members and vehicle 2's trip follow.
                assertThat(RawSql.texts(db, "SELECT shipment_id::text FROM fulfillment.package WHERE id IN "
                        + "(?::uuid, ?::uuid) ORDER BY id", id('c', 3), id('c', 4))).containsOnly(split);
                assertThat(RawSql.texts(db, "SELECT shipment_id::text FROM fulfillment.package WHERE id IN "
                        + "(?::uuid, ?::uuid) ORDER BY id", id('c', 1), id('c', 2))).containsOnly(kept);
                assertThat(RawSql.number(db, "SELECT count(*) FROM fulfillment.load_plan_package lp JOIN "
                        + "fulfillment.package p ON p.id = lp.package_id WHERE lp.active AND lp.shipment_id <> "
                        + "p.shipment_id")).as("every held carton and its member agree").isZero();
                assertThat(RawSql.text(db, "SELECT shipment_id::text FROM fulfillment.dispatch_load_shipment WHERE "
                        + "load_id = ?::uuid AND active", id('d', 2))).isEqualTo(split);
                assertThat(RawSql.text(db, "SELECT shipment_id::text FROM fulfillment.dispatch_load_shipment WHERE "
                        + "load_id = ?::uuid AND active", id('d', 1))).isEqualTo(kept);
                assertThat(RawSql.number(db, "SELECT version FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                        id('d', 2))).as("its printed pack is out of date").isEqualTo(1);
                assertThat(RawSql.text(db, "SELECT shipments_span_vehicles::text FROM fulfillment.load_plan WHERE id = "
                        + "?::uuid", WAITING)).isEqualTo("false");

                // The plan on its way: the LP-3 model kept, nothing split.
                assertThat(RawSql.text(db, "SELECT shipments_span_vehicles::text FROM fulfillment.load_plan WHERE id = "
                        + "?::uuid", ON_ITS_WAY)).isEqualTo("true");
                assertThat(RawSql.number(db, "SELECT package_count FROM fulfillment.shipment WHERE id = ?::uuid",
                        id('b', 2))).isEqualTo(4);
                assertThat(RawSql.number(db, "SELECT count(*) FROM fulfillment.shipment WHERE code LIKE 'SO-UP-2-%'"))
                        .isEqualTo(1);
                assertThat(RawSql.number(db, "SELECT count(*) FROM fulfillment.dispatch_load_shipment WHERE "
                        + "shipment_id = ?::uuid AND active", id('b', 2))).isEqualTo(2);

                // BR-56 from now on.
                RawSql.refusedBy(db, "tg_dispatch_load_shipment_check", "a shipment on a second live trip",
                        "INSERT INTO fulfillment.dispatch_load_shipment (id, load_id, shipment_id, active, added_at, "
                                + "added_by) VALUES (gen_random_uuid(), ?::uuid, ?::uuid, true, now(), " + EDITOR + ")",
                        id('d', 2), kept);
                RawSql.refusedBy(db, "tg_package_in_load_plan", "a held carton moved without its plan member",
                        "UPDATE fulfillment.package SET shipment_id = ?::uuid WHERE id = ?::uuid", split, id('c', 1));
                RawSql.refusedBy(db, "tg_load_plan_shipments_span", "a plan put on the LP-3 model",
                        "UPDATE fulfillment.load_plan SET shipments_span_vehicles = true WHERE id = ?::uuid", WAITING);
                // A plan kept on the LP-3 model may still list its shipment on its own trips (a trip taken off and put
                // back, as a replacement after a controlled cancel does).
                RawSql.update(db, "UPDATE fulfillment.dispatch_load_shipment SET active = false, removed_at = now(), "
                        + "removed_by = " + EDITOR + " WHERE load_id = ?::uuid", id('d', 4));
                assertThat(RawSql.update(db, "UPDATE fulfillment.dispatch_load_shipment SET active = true, "
                        + "removed_at = NULL, removed_by = NULL WHERE load_id = ?::uuid", id('d', 4))).isEqualTo(1);
            }
        }
    }

    /**
     * Plan {@code n} (1: waiting, 2: on its way) with vehicles 1 and 2, shipment {@code b<n>} of four cartons (two per
     * vehicle) and a trip per vehicle listing it; plan 2's first trip DISPATCHED.
     */
    private static void seed(Connection db) throws Exception {
        RawSql.update(db, "SET session_replication_role = replica");
        for (int n = 1; n <= 2; n++) {
            String plan = id('a', n);
            String shipment = id('b', n);
            String order = id('7', n);
            String pack = id('8', n);
            // The split inserts a shipment of the same order and check session: both must exist for its foreign keys.
            RawSql.update(db, "INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, "
                    + "total_amount, currency, placed_at, created_at) VALUES (?::uuid, ?, gen_random_uuid(), "
                    + "gen_random_uuid(), 'PACKED', 1000000, 'VND', now(), now())", order, "SO-UP-" + n);
            RawSql.update(db, "INSERT INTO fulfillment.pack (id, pick_id, status, version, created_at) "
                    + "VALUES (?::uuid, gen_random_uuid(), 'PENDING', 0, now())", pack);
            RawSql.update(db, """
                    INSERT INTO fulfillment.load_plan (id, code, request_id, warehouse_id, source_type, selection_mode,
                        status, calculated_at, confirmed_at, confirmed_by, consolidation_allowed, version, created_at)
                    VALUES (?::uuid, ?, gen_random_uuid(), %s, 'ORDER', 'SINGLE_TYPE', 'CONFIRMED', now(), now(), %s,
                        true, 3, now())""".formatted(HCM, EDITOR), plan, "LP-UP-" + n);
            RawSql.update(db, """
                    INSERT INTO fulfillment.shipment (id, pack_id, order_id, status, code, warehouse_id, package_count,
                        ready_at, created_at, created_by)
                    VALUES (?::uuid, ?::uuid, ?::uuid, 'READY_TO_DISPATCH', ?, %s, 4, now(), now(),
                        'test')""".formatted(HCM), shipment, pack, order, "SO-UP-" + n + "-S1");
            for (int seq = 1; seq <= 2; seq++) {
                String vehicle = id(n == 1 ? 'e' : 'f', seq);
                String trip = id('d', (n - 1) * 2 + seq);
                RawSql.update(db, """
                        INSERT INTO fulfillment.load_plan_vehicle (id, load_plan_id, seq, active, vehicle_type_id,
                            vehicle_code, vehicle_kind, inner_length_mm, inner_width_mm, inner_height_mm, max_payload_kg)
                        VALUES (?::uuid, ?::uuid, ?, true, gen_random_uuid(), 'TRUCK-UP', 'TRUCK', 2000, 1000, 1000,
                            1000)""", vehicle, plan, seq);
                for (int k = 1; k <= 2; k++) {
                    String carton = n == 1 ? id('c', (seq - 1) * 2 + k) : id('9', (seq - 1) * 2 + k);
                    RawSql.update(db, """
                            INSERT INTO fulfillment.package (id, pack_id, package_no, label_code, status, sealed_at,
                                weight_kg, length_cm, width_cm, height_cm, shipment_id)
                            VALUES (?::uuid, ?::uuid, ?, ?, 'SEALED', now(), 10, 100, 100, 100, ?::uuid)""",
                            carton, pack, (seq - 1) * 2 + k, "PKG-UP-" + n + "-" + seq + k, shipment);
                    RawSql.update(db, """
                            INSERT INTO fulfillment.load_plan_package (id, load_plan_id, package_id, shipment_id, active,
                                added_at)
                            VALUES (gen_random_uuid(), ?::uuid, ?::uuid, ?::uuid, true, now())""", plan, carton,
                            shipment);
                    RawSql.update(db, """
                            INSERT INTO fulfillment.load_placement (id, load_plan_id, load_plan_vehicle_id, package_id,
                                x_mm, y_mm, z_mm, w_mm, h_mm, d_mm, orientation)
                            VALUES (gen_random_uuid(), ?::uuid, ?::uuid, ?::uuid, 0, 0, ?, 1000, 1000, 1000, 0)""",
                            plan, vehicle, carton, (k - 1) * 1000);
                }
                boolean left = n == 2 && seq == 1;
                if (left) {
                    RawSql.update(db, """
                            INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, load_plan_vehicle_id,
                                vehicle_plate, status, booked_at, loading_started_at, dispatched_at, dispatched_by,
                                carrier_representative, shipment_count, package_count, waybill_no, version, created_at)
                            VALUES (?::uuid, ?, gen_random_uuid(), %s, ?::uuid, '51C-UP', 'DISPATCHED', now(), now(),
                                now(), %s, 'Tai', 1, 2, 'WB-UP-LP3', 2, now())""".formatted(HCM, EDITOR), trip,
                            "LD-UP-" + n + seq, vehicle);
                } else {
                    RawSql.update(db, """
                            INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, load_plan_vehicle_id,
                                status, version, created_at)
                            VALUES (?::uuid, ?, gen_random_uuid(), %s, ?::uuid, 'PLANNED', 0, now())"""
                            .formatted(HCM), trip, "LD-UP-" + n + seq, vehicle);
                }
                RawSql.update(db, """
                        INSERT INTO fulfillment.dispatch_load_shipment (id, load_id, shipment_id, active, added_at,
                            added_by)
                        VALUES (gen_random_uuid(), ?::uuid, ?::uuid, true, now(), %s)""".formatted(EDITOR), trip,
                        shipment);
            }
        }
        RawSql.update(db, "SET session_replication_role = DEFAULT");
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration", "classpath:db/demo")
                .target(target)
                .load();
    }
}
