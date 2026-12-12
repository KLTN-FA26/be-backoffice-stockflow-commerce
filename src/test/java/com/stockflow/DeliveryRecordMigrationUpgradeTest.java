package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270331000100 - V20270331000500 on the real upgrade path (kltn-docs 09 §4.3, BR-28, BR-50; delivery round P5): the
 * outcomes recorded before delivery records existed - a shipment DELIVERED by the warehouse manager with its proof of
 * delivery (late in the evening, UTC, so the next day in Vietnam), one DELIVERY_FAILED for LOST, one RETURNED with no
 * reason (the carrier's report of before), one still HANDED_OVER - and the order's delivered shipment. Afterwards: each
 * shipment with an outcome has one record, entered on behalf, recorded by and at its outcome, a delivery dated the
 * Vietnam day and its proof tied to it, a failure keeping its reason (OTHER when it had none); the one still on its way
 * has none; the shipment and the order's shipment carry delivered_on; a record is append-only, a second is refused, and
 * a new failure with LOST is refused while the old row keeps it.
 */
class DeliveryRecordMigrationUpgradeTest {

    private static final String BEFORE = "20270330000400";
    private static final String LAST = "20270331000500";
    private static final String LOAD = "00000000-0000-4000-8000-0000000d5001";
    private static final String DELIVERED = "00000000-0000-4000-8000-0000000d5002";
    private static final String LOST = "00000000-0000-4000-8000-0000000d5003";
    private static final String RETURNED = "00000000-0000-4000-8000-0000000d5004";
    private static final String ON_ITS_WAY = "00000000-0000-4000-8000-0000000d5005";
    private static final String POD = "00000000-0000-4000-8000-0000000d5006";
    private static final String EDITOR = "md5('demo:user:editor')::uuid";
    /** 18:30 UTC on 1 March is 01:30 on 2 March in Vietnam. */
    private static final String EVENING = "timestamptz '2027-03-01 18:30:00+00'";

    @Test
    void everyOutcomeOfBeforeHasItsRecord() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);

                var result = flyway(postgres, LAST).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly("20270331000100",
                        "20270331000200", "20270331000300", "20270331000400", "20270331000500");

                assertThat(RawSql.texts(db, """
                        SELECT s.code || '|' || r.result || '|' || coalesce(r.failure_reason, '-') || '|'
                               || coalesce(r.delivered_on::text, '-') || '|' || r.entered_on_behalf || '|'
                               || (r.recorded_at = s.outcome_at) || '|' || (r.recorded_by = s.outcome_by) || '|'
                               || (r.load_id = s.load_id)
                          FROM fulfillment.delivery_record r JOIN fulfillment.shipment s ON s.id = r.shipment_id
                         WHERE s.load_id = ?::uuid ORDER BY s.code""", LOAD))
                        .containsExactly("SO-UP-D5-S1|DELIVERED|-|2027-03-02|true|true|true|true",
                                "SO-UP-D5-S2|FAILED|LOST|-|true|true|true|true",
                                "SO-UP-D5-S3|FAILED|OTHER|-|true|true|true|true");
                assertThat(RawSql.number(db, "SELECT count(*) FROM fulfillment.delivery_record WHERE shipment_id = "
                        + "?::uuid", ON_ITS_WAY)).as("still with the driver: no record").isZero();
                assertThat(RawSql.text(db, "SELECT delivered_on::text FROM fulfillment.shipment WHERE id = ?::uuid",
                        DELIVERED)).isEqualTo("2027-03-02");
                assertThat(RawSql.text(db, "SELECT (f.delivery_record_id = r.id)::text FROM fulfillment.shipment_pod_file f "
                        + "JOIN fulfillment.delivery_record r ON r.shipment_id = f.shipment_id WHERE f.id = ?::uuid", POD))
                        .isEqualTo("true");
                assertThat(RawSql.text(db, "SELECT delivered_on::text FROM ordering.order_shipment WHERE id = ?::uuid",
                        DELIVERED)).isEqualTo("2027-03-02");

                RawSql.refusedBy(db, "is what was recorded at the delivery point", "a backfilled record rewritten",
                        "UPDATE fulfillment.delivery_record SET receipt_reservation = 'x' WHERE shipment_id = ?::uuid",
                        DELIVERED);
                RawSql.refusedBy(db, "tg_delivery_record_check", "a second record of a delivered shipment",
                        "INSERT INTO fulfillment.delivery_record (id, shipment_id, load_id, result, delivered_on, "
                                + "recorded_by, recorded_at) VALUES (gen_random_uuid(), ?::uuid, ?::uuid, 'DELIVERED', "
                                + "current_date, " + EDITOR + ", now())", DELIVERED, LOAD);
                RawSql.refusedBy(db, "tg_shipment_failure_reason_retired", "a new failure for LOST",
                        "UPDATE fulfillment.shipment SET status = 'DELIVERY_FAILED', failure_reason = 'LOST', "
                                + "outcome_at = now(), outcome_by = " + EDITOR + " WHERE id = ?::uuid", ON_ITS_WAY);
                assertThat(RawSql.text(db, "SELECT failure_reason FROM fulfillment.shipment WHERE id = ?::uuid", LOST))
                        .as("the row of before keeps its reason").isEqualTo("LOST");
            }
        }
    }

    /** A trip of before with four shipments: delivered with a proof, failed LOST, returned with no reason, on its way. */
    private static void seed(Connection db) throws Exception {
        RawSql.update(db, "SET session_replication_role = replica");
        RawSql.update(db, """
                INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, vehicle_plate, driver_name,
                    status, waybill_no, booked_at, loading_started_at, dispatched_at, dispatched_by, shipment_count,
                    package_count, version, created_at)
                VALUES (?::uuid, 'LD-UP-D5', gen_random_uuid(), md5('demo:wh:HCM')::uuid, '51C-5', 'Tai', 'DISPATCHED',
                    'WB-UP-D5', now() - interval '20 days', now() - interval '20 days', now() - interval '20 days',
                    md5('demo:user:editor')::uuid, 4, 4, 3, now())""", LOAD);
        String[][] rows = {
                {DELIVERED, "S1", "'DELIVERED'", "NULL", EVENING},
                {LOST, "S2", "'DELIVERY_FAILED'", "'LOST'", "now() - interval '3 days'"},
                {RETURNED, "S3", "'RETURNED'", "NULL", "now() - interval '2 days'"},
                {ON_ITS_WAY, "S4", "'HANDED_OVER'", "NULL", "NULL"}};
        for (String[] r : rows) {
            RawSql.update(db, """
                    INSERT INTO fulfillment.shipment (id, order_id, status, code, warehouse_id, ready_at, handed_over_at,
                        handed_over_by, load_id, failure_reason, outcome_at, outcome_by, created_at)
                    VALUES (?::uuid, (SELECT id FROM ordering.customer_order ORDER BY id LIMIT 1), %s, 'SO-UP-D5-%s',
                        md5('demo:wh:HCM')::uuid, now() - interval '30 days', now() - interval '20 days',
                        md5('demo:user:editor')::uuid, ?::uuid, %s, %s, %s, now())""".formatted(r[2], r[1], r[3], r[4],
                    "NULL".equals(r[4]) ? "NULL" : EDITOR), r[0], LOAD);
            RawSql.update(db, """
                    INSERT INTO fulfillment.dispatch_load_shipment (id, load_id, shipment_id, active, added_at, added_by)
                    VALUES (gen_random_uuid(), ?::uuid, ?::uuid, true, now() - interval '25 days',
                        md5('demo:user:editor')::uuid)""", LOAD, r[0]);
        }
        RawSql.update(db, """
                INSERT INTO fulfillment.shipment_pod_file (id, shipment_id, storage_key, file_name, content_type,
                    size_bytes, uploaded_by, uploaded_at)
                VALUES (?::uuid, ?::uuid, 'documents/2027/03/01/pod.pdf', 'bien-ban.pdf', 'application/pdf', 100,
                    md5('demo:user:editor')::uuid, now() - interval '9 days')""", POD, DELIVERED);
        RawSql.update(db, """
                INSERT INTO ordering.order_shipment (id, order_id, status, amount, handed_over_at, handed_over_by,
                    outcome_at, outcome_by, shipment_code, package_count)
                VALUES (?::uuid, (SELECT id FROM ordering.customer_order ORDER BY id LIMIT 1), 'DELIVERED', 1000,
                    now() - interval '20 days', md5('demo:user:editor')::uuid, %s, md5('demo:user:editor')::uuid,
                    'SO-UP-D5-S1', 1)""".formatted(EVENING), DELIVERED);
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
