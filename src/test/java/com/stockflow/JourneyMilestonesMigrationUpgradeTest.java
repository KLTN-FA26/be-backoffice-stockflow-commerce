package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270330000100 - V20270330000300 on the real upgrade path (kltn-docs 09 §4.5, BR-51, BR-55; delivery round P4): rows
 * as the manual-shipping era wrote them - a trip that left (DISPATCHED, booked, no driver on the app) with PICKED_UP
 * typed by the warehouse manager and IN_TRANSIT written by the carrier's webhook (nobody). Afterwards: both milestones
 * stay, with their carrier time, not entered on behalf; uk_tracking_milestone is the partial index (once per trip for
 * DEPARTED, RETURNED and the kinds of before) beside uk_tracking_milestone_arrived; a new PICKED_UP is refused; the
 * trip of before is departed and brought back on the driver's behalf (q3), DEPARTED once; the role DRIVER holds
 * driver-trips:* and moved its version.
 */
class JourneyMilestonesMigrationUpgradeTest {

    private static final String BEFORE = "20270329000500";
    private static final String LAST = "20270330000300";
    private static final String LOAD = "00000000-0000-4000-8000-0000000f1001";
    private static final String SHIPMENT = "00000000-0000-4000-8000-0000000f1002";
    private static final String EDITOR = "md5('demo:user:editor')::uuid";

    @Test
    void theMilestonesOfBeforeStayAndTheDriversComeIn() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);
                long driverVersion = RawSql.number(db, "SELECT version FROM identity.app_role WHERE code = 'DRIVER'");

                var result = flyway(postgres, LAST).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly("20270330000100",
                        "20270330000200", "20270330000300");

                // The milestones of before, as they were.
                assertThat(RawSql.texts(db, "SELECT milestone || '|' || (carrier_reported_at IS NOT NULL) || '|' "
                        + "|| entered_on_behalf || '|' || coalesce(recorded_by::text, 'webhook') || '|' "
                        + "|| (shipment_id IS NULL) FROM fulfillment.tracking_milestone WHERE load_id = ?::uuid "
                        + "ORDER BY milestone DESC", LOAD))
                        .containsExactly("PICKED_UP|true|false|" + RawSql.text(db, "SELECT " + EDITOR + "::text")
                                + "|true", "IN_TRANSIT|true|false|webhook|true");

                // The unique rule is partial now, and ARRIVED has its own.
                assertThat(RawSql.number(db, "SELECT count(*) FROM pg_constraint WHERE conname = 'uk_tracking_milestone'"))
                        .as("no longer a constraint").isZero();
                assertThat(RawSql.text(db, "SELECT indexdef FROM pg_indexes WHERE schemaname = 'fulfillment' "
                        + "AND indexname = 'uk_tracking_milestone'")).contains("UNIQUE").contains("WHERE");
                assertThat(RawSql.text(db, "SELECT indexdef FROM pg_indexes WHERE schemaname = 'fulfillment' "
                        + "AND indexname = 'uk_tracking_milestone_arrived'")).contains("UNIQUE").contains("ARRIVED");

                // Nothing of before is written again; the trip of before is brought back on the driver's behalf.
                RawSql.refusedBy(db, "tg_tracking_milestone_journey", "a new PICKED_UP",
                        "INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, carrier_reported_at, "
                                + "recorded_at, recorded_by) VALUES (gen_random_uuid(), ?::uuid, 'PICKED_UP', now(), "
                                + "now(), " + EDITOR + ")", LOAD);
                RawSql.refusedBy(db, "tg_tracking_milestone_journey", "ARRIVED before DEPARTED",
                        "INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, shipment_id, recorded_at, "
                                + "recorded_by) VALUES (gen_random_uuid(), ?::uuid, 'ARRIVED', ?::uuid, now(), "
                                + EDITOR + ")", LOAD, SHIPMENT);
                RawSql.update(db, "INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, "
                        + "recorded_by, entered_on_behalf, note) VALUES (gen_random_uuid(), ?::uuid, 'DEPARTED', now(), "
                        + EDITOR + ", true, 'Xe đi trước khi có app')", LOAD);
                RawSql.refusedBy(db, "uk_tracking_milestone", "DEPARTED twice",
                        "INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by, "
                                + "entered_on_behalf, note) VALUES (gen_random_uuid(), ?::uuid, 'DEPARTED', now(), "
                                + EDITOR + ", true, 'again')", LOAD);
                RawSql.refusedBy(db, "tg_tracking_milestone_journey", "back while its shipment has no outcome",
                        "INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by, "
                                + "entered_on_behalf, note) VALUES (gen_random_uuid(), ?::uuid, 'RETURNED', now(), "
                                + EDITOR + ", true, 'Xe đã về')", LOAD);
                RawSql.refusedBy(db, "tg_dispatch_load_completed", "COMPLETED without RETURNED",
                        "UPDATE fulfillment.dispatch_load SET status = 'COMPLETED', completed_at = now(), "
                                + "completed_by = " + EDITOR + ", completed_on_behalf = true WHERE id = ?::uuid", LOAD);

                // driver-trips is the role DRIVER's, and its version moved (ADR-0008).
                assertThat(RawSql.texts(db, """
                        SELECT p.code FROM identity.role_permission rp
                          JOIN identity.permission p ON p.id = rp.permission_id
                          JOIN identity.app_role r ON r.id = rp.role_id
                         WHERE r.code = 'DRIVER' ORDER BY p.code""")).containsExactly("driver-trips:READ",
                        "driver-trips:UPDATE", "driver-trips:VIEW_PAGE");
                assertThat(RawSql.number(db, "SELECT version FROM identity.app_role WHERE code = 'DRIVER'"))
                        .isEqualTo(driverVersion + 1);
            }
        }
    }

    /** A trip of before that left with one shipment, its journey typed by the manager and reported by the webhook. */
    private static void seed(Connection db) throws Exception {
        RawSql.update(db, "SET session_replication_role = replica");
        RawSql.update(db, """
                INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, vehicle_plate, driver_name,
                    status, waybill_no, booked_at, loading_started_at, dispatched_at, dispatched_by, shipment_count,
                    package_count, version, created_at)
                VALUES (?::uuid, 'LD-UP-J1', gen_random_uuid(), md5('demo:wh:HCM')::uuid, '51C-9', 'Tai', 'DISPATCHED',
                    'WB-UP-J1', now() - interval '1 day', now() - interval '1 day', now() - interval '1 day',
                    md5('demo:user:editor')::uuid, 1, 1, 3, now())""", LOAD);
        RawSql.update(db, """
                INSERT INTO fulfillment.shipment (id, order_id, status, code, warehouse_id, ready_at, handed_over_at,
                    handed_over_by, load_id, created_at)
                VALUES (?::uuid, (SELECT id FROM ordering.customer_order ORDER BY id LIMIT 1), 'HANDED_OVER',
                    'SO-UP-J1-S1', md5('demo:wh:HCM')::uuid, now() - interval '2 days', now() - interval '1 day',
                    md5('demo:user:editor')::uuid, ?::uuid, now())""", SHIPMENT, LOAD);
        RawSql.update(db, """
                INSERT INTO fulfillment.dispatch_load_shipment (id, load_id, shipment_id, active, added_at, added_by)
                VALUES (gen_random_uuid(), ?::uuid, ?::uuid, true, now() - interval '2 days',
                    md5('demo:user:editor')::uuid)""", LOAD, SHIPMENT);
        RawSql.update(db, """
                INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, carrier_reported_at, recorded_at,
                    recorded_by)
                VALUES (gen_random_uuid(), ?::uuid, 'PICKED_UP', now() - interval '20 hours', now() - interval '19 hours',
                        md5('demo:user:editor')::uuid),
                       (gen_random_uuid(), ?::uuid, 'IN_TRANSIT', now() - interval '18 hours', now() - interval '18 hours',
                        NULL)""", LOAD, LOAD);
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
