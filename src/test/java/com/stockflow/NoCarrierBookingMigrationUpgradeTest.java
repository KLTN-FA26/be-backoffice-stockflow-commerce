package com.stockflow;

import com.stockflow.fulfillment.internal.domain.WaybillNumber;
import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V20270317000100 on the real upgrade path (owner decisions NC-1 ... NC-6, 04/12/2026: a vehicle is booked without a
 * carrier, the system makes the waybill number). Rows as the carrier era wrote them: loads booked with a carrier, one
 * of them with no number and two of them booked on one Vietnamese day around midnight, a cancelled load with the
 * number of a live one, a shipment and the order's copy carrying the carrier's name, a cancelled booking, the
 * publications of the two events that carried it, the permissions. Afterwards: the carrier is gone everywhere; a
 * booked vehicle with no number has one, made in the order it was booked, from its Vietnamese day; every other number
 * is kept; the number is one live load's across the system; the publications still waiting lost the field, in
 * Jackson's form, and the one completed is left alone; the roles that lost a permission moved their version. A
 * number two live loads of different carriers held stops the migration.
 */
class NoCarrierBookingMigrationUpgradeTest {

    private static final String BEFORE = "20270315000300";
    private static final String LAST = "20270317000100";

    private static final String C1 = "00000000-0000-4000-8000-0000000c0001";
    private static final String C2 = "00000000-0000-4000-8000-0000000c0002";
    private static final String HCM = "md5('demo:wh:HCM')::uuid";

    private static String load(int n) {
        return "00000000-0000-4000-8000-0000000d000" + n;
    }

    @Test
    void theCarrierGoesTheNumberIsTheSystems() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);
                long managerVersion = RawSql.number(db,
                        "SELECT version FROM identity.app_role WHERE code = 'WAREHOUSE_MANAGER'");
                String prefix = RawSql.text(db, "SELECT prefix FROM warehouse.warehouse WHERE id = " + HCM);

                var result = flyway(postgres, LAST).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(LAST);

                // The carrier is gone everywhere.
                assertThat(RawSql.number(db, """
                        SELECT count(*) FROM information_schema.columns
                         WHERE (table_schema, table_name, column_name) IN (
                               ('fulfillment', 'dispatch_load', 'carrier_id'),
                               ('fulfillment', 'load_booking_cancellation', 'carrier_id'),
                               ('fulfillment', 'shipment', 'carrier_id'), ('fulfillment', 'shipment', 'carrier'),
                               ('ordering', 'order_shipment', 'carrier_name'))
                            OR (table_schema = 'fulfillment' AND table_name = 'carrier')""")).isZero();
                assertThat(RawSql.number(db, "SELECT count(*) FROM information_schema.tables WHERE table_schema = "
                        + "'fulfillment' AND table_name = 'carrier'")).isZero();

                // Numbers: kept, or made in booking order from the Vietnamese day (17:30Z is the next day there).
                LocalDate day = LocalDate.of(2026, 12, 4);
                assertThat(RawSql.text(db, "SELECT waybill_no FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                        load(5))).as("booked first, 00:30 on the 4th in Vietnam")
                        .isEqualTo(WaybillNumber.make("SFC", prefix, day, 1));
                assertThat(RawSql.text(db, "SELECT waybill_no FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                        load(1))).as("booked second").isEqualTo(WaybillNumber.make("SFC", prefix, day, 2));
                assertThat(RawSql.text(db, "SELECT waybill_no FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                        load(2))).isEqualTo("XT-1");
                assertThat(RawSql.text(db, "SELECT waybill_no FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                        load(3))).isEqualTo("AHM-9");
                assertThat(RawSql.text(db, "SELECT coalesce(waybill_no, 'none') FROM fulfillment.dispatch_load "
                        + "WHERE id = ?::uuid", load(4))).as("not booked: no number").isEqualTo("none");
                assertThat(RawSql.text(db, "SELECT waybill_no FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                        load(6))).as("a cancelled load keeps what it had").isEqualTo("XT-1");
                assertThat(RawSql.text(db, "SELECT last_seq::text FROM fulfillment.waybill_counter WHERE day = ?::date",
                        day.toString())).isEqualTo("2");
                assertThat(RawSql.texts(db, "SELECT waybill_no FROM fulfillment.dispatch_load WHERE waybill_no LIKE "
                        + "'SFC-%' ORDER BY waybill_no")).hasSize(2);
                assertThat(RawSql.text(db, "SELECT to_regclass('fulfillment.waybill_change')::text"))
                        .as("the waybill history is gone").isNull();

                // One number is one live load's across the system; a cancelled load may hold it.
                RawSql.refusedBy(db, "uk_dispatch_load_waybill", "the number of a live load on another live load",
                        "UPDATE fulfillment.dispatch_load SET waybill_no = 'XT-1', status = 'LOADING', "
                                + "loading_started_at = now() WHERE id = ?::uuid", load(1));
                assertThat(RawSql.update(db, "UPDATE fulfillment.dispatch_load SET cancel_reason = 'again' "
                        + "WHERE id = ?::uuid", load(6))).isEqualTo(1);

                // Events still waiting lost the field in Jackson's form; the completed one is untouched.
                assertThat(RawSql.text(db, "SELECT serialized_event FROM event_publication WHERE id = ?::uuid",
                        "00000000-0000-4000-8000-0000000e0001"))
                        .isEqualTo("{\"eventId\":\"e1\",\"loadCode\":\"LD-1\",\"waybillNo\":\"XT-1\"}");
                assertThat(RawSql.text(db, "SELECT serialized_event FROM event_publication WHERE id = ?::uuid",
                        "00000000-0000-4000-8000-0000000e0002"))
                        .isEqualTo("{\"eventId\":\"e2\",\"packageCount\":3,\"loadCode\":null}");
                assertThat(RawSql.text(db, "SELECT serialized_event FROM event_publication WHERE id = ?::uuid",
                        "00000000-0000-4000-8000-0000000e0003"))
                        .as("a completed publication is history").contains("\"carrierName\":\"GHN\"");

                // The permissions of the carrier catalogue and of correcting a number are gone; the bulk import stays.
                assertThat(RawSql.number(db, "SELECT count(*) FROM identity.permission WHERE code LIKE "
                        + "'fulfillment-carriers:%' OR code LIKE 'fulfillment-waybill-corrections:%'")).isZero();
                assertThat(RawSql.number(db, "SELECT count(*) FROM identity.permission WHERE code LIKE "
                        + "'fulfillment-waybill-imports:%'")).isEqualTo(2);
                assertThat(RawSql.number(db, "SELECT version FROM identity.app_role WHERE code = 'WAREHOUSE_MANAGER'"))
                        .as("lost grants: moved once").isEqualTo(managerVersion + 1);

                // The new columns and the import's price.
                RawSql.update(db, "UPDATE fulfillment.dispatch_load SET booking_note = 'gate 3' WHERE id = ?::uuid",
                        load(1));
                RawSql.refusedBy(db, "ck_dispatch_load_booking_note", "a note on a planned vehicle",
                        "UPDATE fulfillment.dispatch_load SET booking_note = 'x' WHERE id = ?::uuid", load(4));
                assertThat(RawSql.number(db, "SELECT count(*) FROM information_schema.columns WHERE table_schema = "
                        + "'fulfillment' AND table_name IN ('waybill_import_row') AND column_name = 'agreed_price'"))
                        .isEqualTo(1);
            }
        }
    }

    @Test
    void aNumberTwoLiveLoadsOfDifferentCarriersHeldStopsTheMigration() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                carriers(db);
                // Unique within a carrier, as it was: the same number of two carriers is allowed until now.
                loadRow(db, 2, "LOADING", C1, "SAME-1", "now()");
                loadRow(db, 3, "LOADING", C2, "SAME-1", "now()");

                assertThatThrownBy(() -> flyway(postgres, LAST).migrate()).isInstanceOf(FlywayException.class)
                        .hasMessageContaining("held by more than one live load").hasMessageContaining("SAME-1");
                assertThat(RawSql.number(db, "SELECT count(*) FROM information_schema.tables WHERE table_schema = "
                        + "'fulfillment' AND table_name = 'carrier'")).as("nothing was dropped").isEqualTo(1);
            }
        }
    }

    private static void carriers(Connection db) throws Exception {
        for (String id : new String[] {C1, C2}) {
            RawSql.update(db, """
                    INSERT INTO fulfillment.carrier (id, code, name, status, version, created_at)
                    VALUES (?::uuid, 'C-' || right(?, 4), 'Carrier ' || right(?, 4), 'ACTIVE', 0, now())""", id, id, id);
        }
    }

    private static void loadRow(Connection db, int n, String status, String carrier, String waybill, String bookedAt)
            throws Exception {
        boolean planned = "PLANNED".equals(status);
        RawSql.update(db, "SET session_replication_role = replica");
        RawSql.update(db, "INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, carrier_id, "
                + "load_plan_vehicle_id, vehicle_plate, driver_name, status, booked_at, loading_started_at, "
                + "waybill_no, version, created_at) VALUES (?::uuid, ?, gen_random_uuid(), " + HCM + ", "
                + (planned ? "NULL" : "?::uuid") + ", gen_random_uuid(), "
                + (planned ? "NULL, NULL" : "'51C-" + n + "', 'An'") + ", ?, "
                + (planned ? "NULL" : bookedAt) + ", " + ("LOADING".equals(status) ? "now()" : "NULL") + ", ?, 0, now())",
                planned ? new Object[] {load(n), "LD-UP-" + n, status, waybill}
                        : new Object[] {load(n), "LD-UP-" + n, carrier, status, waybill});
        RawSql.update(db, "SET session_replication_role = DEFAULT");
    }

    private static void seed(Connection db) throws Exception {
        carriers(db);
        // 1: booked 02:00Z on the 4th, no number; 5: booked 17:30Z on the 3rd (00:30 on the 4th in Vietnam), no number.
        loadRow(db, 1, "VEHICLE_BOOKED", C1, null, "timestamptz '2026-12-04 02:00+00'");
        loadRow(db, 5, "VEHICLE_BOOKED", C1, null, "timestamptz '2026-12-03 17:30+00'");
        loadRow(db, 2, "LOADING", C1, "XT-1", "now()");
        loadRow(db, 4, "PLANNED", null, null, null);
        RawSql.update(db, "SET session_replication_role = replica");
        // 3: dispatched through another carrier; 6: cancelled, with the number of a live load.
        RawSql.update(db, """
                INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, carrier_id, vehicle_plate,
                    status, loading_started_at, dispatched_at, dispatched_by, shipment_count, package_count, waybill_no,
                    version, created_at)
                VALUES (?::uuid, 'LD-UP-3', gen_random_uuid(), md5('demo:wh:HCM')::uuid, ?::uuid, '51C-3', 'DISPATCHED',
                    now(), now(), md5('demo:user:editor')::uuid, 1, 1, 'AHM-9', 0, now())""", load(3), C2);
        RawSql.update(db, """
                INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, carrier_id, status,
                    cancelled_at, cancel_reason, waybill_no, version, created_at)
                VALUES (?::uuid, 'LD-UP-6', gen_random_uuid(), md5('demo:wh:HCM')::uuid, ?::uuid, 'CANCELLED', now(),
                    'qa', 'XT-1', 0, now())""", load(6), C1);
        RawSql.update(db, "UPDATE fulfillment.shipment SET carrier_id = ?::uuid, carrier = 'Carrier' "
                + "WHERE id = (SELECT id FROM fulfillment.shipment ORDER BY id LIMIT 1)", C1);
        RawSql.update(db, "UPDATE ordering.order_shipment SET carrier_name = 'Carrier' "
                + "WHERE id = (SELECT id FROM ordering.order_shipment ORDER BY id LIMIT 1)");
        RawSql.update(db, """
                INSERT INTO fulfillment.load_booking_cancellation (id, load_id, carrier_id, waybill_no, cancelled_at,
                    reason, version, created_at)
                VALUES (gen_random_uuid(), ?::uuid, ?::uuid, 'OLD-1', now(), 'no truck', 0, now())""", load(4), C1);
        RawSql.update(db, "SET session_replication_role = DEFAULT");
        RawSql.update(db, """
                INSERT INTO event_publication (id, listener_id, event_type, serialized_event, publication_date)
                VALUES (?::uuid, 'l', 'com.stockflow.contracts.VehicleHandedOver',
                        '{"eventId":"e1","loadCode":"LD-1","carrierName":"Xe \\"tải\\" Nhanh","waybillNo":"XT-1"}', now())""",
                "00000000-0000-4000-8000-0000000e0001");
        RawSql.update(db, """
                INSERT INTO event_publication (id, listener_id, event_type, serialized_event, publication_date)
                VALUES (?::uuid, 'l', 'com.stockflow.contracts.ShipmentStatusChanged',
                        '{"eventId":"e2","packageCount":3,"carrierName":null,"loadCode":null}', now())""",
                "00000000-0000-4000-8000-0000000e0002");
        RawSql.update(db, """
                INSERT INTO event_publication (id, listener_id, event_type, serialized_event, publication_date,
                    completion_date)
                VALUES (?::uuid, 'l', 'com.stockflow.contracts.ShipmentStatusChanged',
                        '{"eventId":"e3","carrierName":"GHN"}', now(), now())""",
                "00000000-0000-4000-8000-0000000e0003");
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration", "classpath:db/demo")
                .target(target)
                .load();
    }
}
