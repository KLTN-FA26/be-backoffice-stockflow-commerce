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
 * V20270401000100 on the real upgrade path (delivery round P7a, data design P1a D1): every delivery failure case written
 * before is a D58 case - {@code legacy}, none of the GT columns, still governed by its old CHECKs - and is never turned
 * into a GT case nor sent to AWAITING_CUSTOMER (17 §4.6 step 20: an old case is never reopened).
 *
 * <p>The rows are written with triggers off ({@code session_replication_role = replica}): what is tested is the
 * migration on rows the old rules accepted, not how the application makes them.</p>
 */
class FailureCaseGtMigrationUpgradeTest {

    /** The last migration on the chain before Part 7. */
    private static final String BEFORE = "20270331000900";
    private static final String MIGRATION = "20270401000100";

    private static final String CASE = "00000000-0000-4000-8000-0000000d1c01";

    @Test
    void everyCaseBeforeIsALegacyCase() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).endsWith(MIGRATION);

                assertThat(RawSql.text(db, "SELECT legacy::text || ':' || coalesce(fault_group, '-') || ':' "
                        + "|| coalesce(first_failed_on::text, '-') || ':' || coalesce(failed_shipment_id::text, '-') "
                        + "FROM ordering.delivery_failure_case WHERE id = ?::uuid", CASE))
                        .as("legacy, no GT column").isEqualTo("true:-:-:-");
                assertThat(RawSql.text(db, "SELECT status FROM ordering.delivery_failure_case WHERE id = ?::uuid",
                        CASE)).as("its status kept").isEqualTo("CANCELLED");
                RawSql.update(db, "SET session_replication_role = replica");
                // Reopened as an open case would be (no closure), so that only the GT rule can refuse it: PostgreSQL
                // checks a row's CHECKs by name, and ck_delivery_failure_case_closed comes before _gt.
                RawSql.refusedBy(db, "ck_delivery_failure_case_gt", "a legacy case never waits for the customer",
                        "UPDATE ordering.delivery_failure_case SET status = 'AWAITING_CUSTOMER', closed_at = NULL, "
                                + "closed_by = NULL WHERE id = ?::uuid", CASE);
                RawSql.refusedBy(db, "ck_delivery_failure_case_gt", "a legacy case takes no GT column",
                        "UPDATE ordering.delivery_failure_case SET fault_group = 'CUSTOMER' WHERE id = ?::uuid", CASE);
                RawSql.update(db, "SET session_replication_role = origin");
                RawSql.refusedBy(db, "legacy or not is fixed", "a legacy case does not become a GT case",
                        "UPDATE ordering.delivery_failure_case SET legacy = false WHERE id = ?::uuid", CASE);
            }
        }
    }

    private static void seed(Connection db) throws SQLException {
        RawSql.update(db, "SET session_replication_role = replica");
        RawSql.update(db, "INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, warehouse_id, "
                + "failure_reason, status, opened_at, decided_by, decided_at, decision_note, closed_at, closed_by) "
                + "VALUES (?::uuid, gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), 'LOST', 'CANCELLED', "
                + "NOW(), gen_random_uuid(), NOW(), 'recorded', NOW(), gen_random_uuid())", CASE);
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
