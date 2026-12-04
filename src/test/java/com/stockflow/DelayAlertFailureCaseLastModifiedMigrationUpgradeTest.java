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
 * V20270220120100 on the real upgrade path (SORT-CA-0303): a delay alert and a delivery failure case gain
 * {@code last_modified_at} and {@code last_modified_by}, backfilled with the latest moment the row records. The rows are
 * written before the migration with triggers off ({@code session_replication_role = replica}); what is tested is the
 * migration on rows the old schema accepted - including a CANCELLED case, which {@code tg_delivery_failure_case} refuses
 * to change and which the backfill must still reach, and the trigger being on again after it.
 */
class DelayAlertFailureCaseLastModifiedMigrationUpgradeTest {

    private static final String BEFORE = "20270220110300";
    private static final String MIGRATION = "20270220120100";

    private static final String ORDER = "00000000-0000-4000-8000-00000000e0a1";
    private static final String BATCH = "00000000-0000-4000-8000-00000000e0a2";
    private static final String ALERT_OPEN = "00000000-0000-4000-8000-00000000e0b1";
    private static final String ALERT_CLOSED = "00000000-0000-4000-8000-00000000e0b2";
    private static final String CASE_OPEN = "00000000-0000-4000-8000-00000000e0c1";
    private static final String CASE_CANCELLED = "00000000-0000-4000-8000-00000000e0c2";

    @Test
    void rowsGetTheLatestMomentTheyRecord() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.texts(db, "SELECT id || ' ' || last_modified_at::date || ' ' || "
                        + "coalesce(last_modified_by, '-') FROM ordering.delay_alert ORDER BY id"))
                        .as("an open alert: when it opened; a closed one: when it closed; nobody recorded who")
                        .containsExactly(ALERT_OPEN + " 2026-11-02 -", ALERT_CLOSED + " 2026-11-05 -");
                assertThat(RawSql.texts(db, "SELECT id || ' ' || last_modified_at::date || ' ' || "
                        + "coalesce(last_modified_by, '-') FROM ordering.delivery_failure_case ORDER BY id"))
                        .as("an open case: when it was opened; a cancelled one: when it was closed")
                        .containsExactly(CASE_OPEN + " 2026-11-02 -", CASE_CANCELLED + " 2026-11-04 -");
                assertThat(RawSql.text(db, "SELECT tgenabled FROM pg_trigger WHERE tgname = 'tg_delivery_failure_case'"))
                        .as("the trigger that keeps a closed case closed is on again").isEqualTo("O");

                // From now on the columns are the application's to write.
                RawSql.update(db, "UPDATE ordering.delay_alert SET last_modified_at = NOW(), last_modified_by = 'x' "
                        + "WHERE id = ?::uuid", ALERT_OPEN);
            }
        }
    }

    private static void seed(Connection db) throws SQLException {
        RawSql.update(db, "SET session_replication_role = replica");
        RawSql.update(db, """
                INSERT INTO ordering.delay_alert (id, type, delivery_batch_id, sales_order_id, opened_at, closed_at)
                VALUES (?::uuid, 'DELIVERY_LATE', ?::uuid, ?::uuid, '2026-11-02T08:00:00Z', NULL),
                       (?::uuid, 'PO_NEEDED', ?::uuid, ?::uuid, '2026-11-02T08:00:00Z', '2026-11-05T08:00:00Z')""",
                ALERT_OPEN, BATCH, ORDER, ALERT_CLOSED, BATCH, ORDER);
        RawSql.update(db, """
                INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, receipt_id, receipt_number,
                    warehouse_id, failure_reason, status, created_at, opened_at, goods_back_at, decided_by, decided_at,
                    decision_note, closed_at, closed_by)
                VALUES (?::uuid, ?::uuid, gen_random_uuid(), gen_random_uuid(), 'RR-UPG-1', gen_random_uuid(), 'REFUSED',
                        'OPEN', '2026-11-01T08:00:00Z', '2026-11-02T08:00:00Z', '2026-11-02T08:00:00Z', NULL, NULL, NULL,
                        NULL, NULL),
                       (?::uuid, ?::uuid, gen_random_uuid(), gen_random_uuid(), 'RR-UPG-2', gen_random_uuid(), 'REFUSED',
                        'CANCELLED', '2026-11-01T08:00:00Z', '2026-11-02T08:00:00Z', '2026-11-02T08:00:00Z',
                        gen_random_uuid(), '2026-11-03T08:00:00Z', 'no longer wanted', '2026-11-04T08:00:00Z',
                        gen_random_uuid())""", CASE_OPEN, ORDER, CASE_CANCELLED, ORDER);
        RawSql.update(db, "SET session_replication_role = origin");
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
