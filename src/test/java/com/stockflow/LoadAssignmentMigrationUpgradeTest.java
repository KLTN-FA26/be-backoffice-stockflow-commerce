package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270329000100 - V20270329000400 on the real upgrade path (kltn-docs 09 §5.2, XR-2; delivery round P2): rows as the
 * booking era wrote them - a vehicle booked outside the system with its waybill number, plate, driver, price and note, a
 * vehicle being loaded, one that left, one only planned, the waybill counter of a day, the waybill import permission.
 * Afterwards: the booked trip is PLANNED again with its booking kept on the row, read-only, and written into its booking
 * history; the loading and dispatched trips are untouched; the counter is the trip codes' counter with its sequence kept;
 * the import permission is gone and the roles that held it moved their version; nothing moves into VEHICLE_BOOKED and
 * the booking columns are not written again.
 */
class LoadAssignmentMigrationUpgradeTest {

    private static final String BEFORE = "20270328000500";
    private static final String LAST = "20270329000400";
    private static final String HCM = "md5('demo:wh:HCM')::uuid";

    private static String load(int n) {
        return "00000000-0000-4000-8000-0000000f000" + n;
    }

    @Test
    void bookedTripsArePlannedAgainKeepingTheirBooking() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);
                long managerVersion = RawSql.number(db,
                        "SELECT version FROM identity.app_role WHERE code = 'WAREHOUSE_MANAGER'");

                var result = flyway(postgres, LAST).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly("20270329000100",
                        "20270329000200", "20270329000300", "20270329000400");

                // The booked trip: PLANNED, its booking on the row, read-only, and in its history.
                assertThat(RawSql.text(db, "SELECT status FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                        load(1))).isEqualTo("PLANNED");
                assertThat(RawSql.text(db, "SELECT waybill_no || '|' || vehicle_plate || '|' || driver_name || '|' "
                        + "|| booked_price::bigint || '|' || booking_note FROM fulfillment.dispatch_load "
                        + "WHERE id = ?::uuid", load(1))).isEqualTo("WB-UP-1|51C-1|An|1500000|gate 3");
                assertThat(RawSql.text(db, "SELECT waybill_no || '|' || vehicle_plate || '|' || driver_name || '|' "
                        + "|| booked_price::bigint || '|' || coalesce(cancelled_by::text, 'system') FROM "
                        + "fulfillment.load_booking_cancellation WHERE load_id = ?::uuid", load(1)))
                        .isEqualTo("WB-UP-1|51C-1|An|1500000|system");
                assertThat(RawSql.number(db, "SELECT count(*) FROM fulfillment.load_booking_cancellation "
                        + "WHERE load_id <> ?::uuid", load(1))).as("only the booked trip's").isZero();

                // The others as they were.
                assertThat(RawSql.text(db, "SELECT status FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                        load(2))).isEqualTo("LOADING");
                assertThat(RawSql.text(db, "SELECT status FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                        load(3))).isEqualTo("DISPATCHED");
                assertThat(RawSql.text(db, "SELECT status FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                        load(4))).isEqualTo("PLANNED");

                // The counter is the trip codes'; its sequence goes on from the waybill numbers.
                assertThat(RawSql.text(db, "SELECT to_regclass('fulfillment.waybill_counter')::text")).isNull();
                assertThat(RawSql.number(db, "SELECT last_seq FROM fulfillment.trip_code_counter WHERE warehouse_id = "
                        + HCM + " AND day = date '2026-12-04'")).isEqualTo(3);
                assertThat(RawSql.number(db, "SELECT character_maximum_length FROM information_schema.columns WHERE "
                        + "table_schema = 'fulfillment' AND table_name = 'dispatch_load' AND column_name = 'code'"))
                        .isEqualTo(64);

                // The import's permission is gone; its holders moved their version.
                assertThat(RawSql.number(db, "SELECT count(*) FROM identity.permission WHERE code LIKE "
                        + "'fulfillment-waybill-imports:%'")).isZero();
                assertThat(RawSql.number(db, "SELECT version FROM identity.app_role WHERE code = 'WAREHOUSE_MANAGER'"))
                        .as("lost grants: moved once").isEqualTo(managerVersion + 1);

                // History stays history.
                RawSql.refusedBy(db, "tg_dispatch_load_assignment", "a trip moved into VEHICLE_BOOKED",
                        "UPDATE fulfillment.dispatch_load SET status = 'VEHICLE_BOOKED' WHERE id = ?::uuid", load(4));
                RawSql.refusedBy(db, "tg_dispatch_load_assignment", "the booking of before rewritten",
                        "UPDATE fulfillment.dispatch_load SET booked_price = 1 WHERE id = ?::uuid", load(1));
                RawSql.refusedBy(db, "ck_dispatch_load_assigned", "a planned trip naming a vehicle",
                        "UPDATE fulfillment.dispatch_load SET vehicle_id = (SELECT id FROM fulfillment.vehicle LIMIT 1), "
                                + "driver_user_id = (SELECT user_id FROM fulfillment.driver_profile LIMIT 1), "
                                + "assigned_at = now(), assigned_by = md5('demo:user:editor')::uuid WHERE id = ?::uuid",
                        load(4));
            }
        }
    }

    private static void seed(Connection db) throws Exception {
        RawSql.update(db, "SET session_replication_role = replica");
        // 1: booked outside the system, with everything the booking recorded.
        RawSql.update(db, """
                INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, load_plan_vehicle_id,
                    vehicle_plate, driver_name, driver_phone, status, booked_at, booked_by, waybill_no, booked_price,
                    booked_price_at, booking_note, version, created_at)
                VALUES (?::uuid, 'LD-UP-1', gen_random_uuid(), md5('demo:wh:HCM')::uuid, gen_random_uuid(), '51C-1',
                    'An', '0900000001', 'VEHICLE_BOOKED', now(), md5('demo:user:editor')::uuid, 'WB-UP-1', 1500000,
                    now(), 'gate 3', 1, now())""", load(1));
        // 2: being loaded; 3: left; 4: only planned.
        RawSql.update(db, """
                INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, load_plan_vehicle_id,
                    vehicle_plate, driver_name, status, booked_at, loading_started_at, waybill_no, version, created_at)
                VALUES (?::uuid, 'LD-UP-2', gen_random_uuid(), md5('demo:wh:HCM')::uuid, gen_random_uuid(), '51C-2',
                    'Binh', 'LOADING', now(), now(), 'WB-UP-2', 2, now())""", load(2));
        RawSql.update(db, """
                INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, vehicle_plate, status,
                    loading_started_at, dispatched_at, dispatched_by, shipment_count, package_count, waybill_no,
                    version, created_at)
                VALUES (?::uuid, 'LD-UP-3', gen_random_uuid(), md5('demo:wh:HCM')::uuid, '51C-3', 'DISPATCHED', now(),
                    now(), md5('demo:user:editor')::uuid, 1, 1, 'WB-UP-3', 3, now())""", load(3));
        RawSql.update(db, """
                INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, load_plan_vehicle_id, status,
                    version, created_at)
                VALUES (?::uuid, 'LD-UP-4', gen_random_uuid(), md5('demo:wh:HCM')::uuid, gen_random_uuid(), 'PLANNED',
                    0, now())""", load(4));
        RawSql.update(db, "SET session_replication_role = DEFAULT");
        RawSql.update(db, "INSERT INTO fulfillment.waybill_counter (warehouse_id, day, last_seq) VALUES (" + HCM
                + ", date '2026-12-04', 3)");
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration", "classpath:db/demo")
                .target(target)
                .load();
    }
}
