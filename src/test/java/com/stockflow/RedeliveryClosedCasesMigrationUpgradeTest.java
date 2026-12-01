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
 * The redelivery migrations (V20270202000100 onwards) on a database that already holds closed delivery failure cases,
 * as the VPS does. V20270202000100 backfills {@code goods_back_at} on every case, and the row trigger of
 * V20261121000300 refuses any change to a REDELIVERED or CANCELLED one: with a cancelled case on the VPS the migration
 * failed three deploys in a row (2026-12-01) while the test databases, holding no case at all, passed. The backfill
 * now runs with that trigger off.
 *
 * <p>The cases are written with triggers off, as the old rules accepted them (every CHECK of the table holds); the
 * migrations then run to the end of the chain, so a later one tripping on the same rows fails here too.</p>
 */
class RedeliveryClosedCasesMigrationUpgradeTest {

    /** The last migration before V20270202000100. */
    private static final String BEFORE = "20270201000500";
    private static final String OPEN = "00000000-0000-4000-8000-00000000e0a1";
    private static final String REDELIVERED = "00000000-0000-4000-8000-00000000e0a2";
    private static final String CANCELLED = "00000000-0000-4000-8000-00000000e0a3";
    private static final String OPENED_AT = "2026-11-20T03:00:00Z";

    @Test
    void closedCasesTakeTheBackfillAndStayClosed() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);

                var result = flyway(postgres, null).migrate();
                assertThat(result.success).isTrue();
                assertThat(result.migrations).extracting(m -> m.version).contains("20270202000100");

                assertThat(RawSql.texts(db, "SELECT status || ':' || (goods_back_at = opened_at) FROM "
                        + "ordering.delivery_failure_case ORDER BY id"))
                        .as("every case came back when it was opened, closed ones included")
                        .containsExactly("OPEN:true", "REDELIVERED:true", "CANCELLED:true");
                assertThat(RawSql.text(db, "SELECT tgenabled::text FROM pg_trigger WHERE tgname = "
                        + "'tg_delivery_failure_case'")).as("the trigger is on again").isEqualTo("O");
                // The trigger of the table still guards it (its words for this column: "failure reason is fixed").
                RawSql.refusedBy(db, "delivery failure case " + CANCELLED, "a cancelled case is still guarded",
                        "UPDATE ordering.delivery_failure_case SET failure_note = 'late' WHERE id = ?::uuid",
                        CANCELLED);
            }
        }
    }

    private static void seed(Connection db) throws SQLException {
        RawSql.update(db, "SET session_replication_role = replica");
        String user = "INSERT INTO identity.app_user (id, username, email, status, created_at) VALUES "
                + "('00000000-0000-4000-8000-00000000e0f1', 'upg.redelivery', 'upg.redelivery@example.test', 'ACTIVE', "
                + "NOW())";
        RawSql.update(db, user);
        String by = "00000000-0000-4000-8000-00000000e0f1";
        String insert = "INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, receipt_id, "
                + "receipt_number, warehouse_id, failure_reason, status, opened_at, decided_by, decided_at, "
                + "decision_note, carrier_claim, released_at, released_by, redelivery_shipment_id, redelivered_at, "
                + "closed_at, closed_by) VALUES (?::uuid, gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), ?, "
                + "gen_random_uuid(), 'CUSTOMER_ABSENT', ?, ?::timestamptz, ?::uuid, ?::timestamptz, ?, ?, "
                + "?::timestamptz, ?::uuid, ?::uuid, ?::timestamptz, ?::timestamptz, ?::uuid)";
        // Waiting for Sales.
        RawSql.update(db, insert, OPEN, "RN-UPG-1", "OPEN", OPENED_AT, null, null, null, false, null, null, null,
                null, null, null);
        // Delivered again: the carrier's fault (customer absent), so a carrier claim and no fee.
        RawSql.update(db, insert, REDELIVERED, "RN-UPG-2", "REDELIVERED", OPENED_AT, by, OPENED_AT, "Giao lại", true,
                OPENED_AT, by, "00000000-0000-4000-8000-00000000e0b2", OPENED_AT, OPENED_AT, by);
        // Cancelled by Sales: what failed the VPS.
        RawSql.update(db, insert, CANCELLED, "RN-UPG-3", "CANCELLED", OPENED_AT, by, OPENED_AT, "Khách huỷ", false,
                null, null, null, null, OPENED_AT, by);
        RawSql.update(db, "SET session_replication_role = origin");
    }

    /** {@code target} null: to the end of the chain. */
    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        var config = Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration");
        return (target == null ? config : config.target(target)).load();
    }
}
