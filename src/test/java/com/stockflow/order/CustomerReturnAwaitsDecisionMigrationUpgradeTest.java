package com.stockflow.order;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270202000100 on the real upgrade path: it backfills {@code goods_back_at} on every existing delivery failure case,
 * and the case's trigger refuses any write to a CANCELLED one. A database holding a cancelled case (the deploy of
 * 2026-12-01) stopped the migration until the backfill ran with that trigger off. The case is written with triggers
 * and foreign keys off, as the old rules accepted it; the migrations after it run too, as a deploy would.
 */
class CustomerReturnAwaitsDecisionMigrationUpgradeTest {

    private static final String BEFORE = "20270201000500";

    @Test
    void aCancelledCaseIsBackfilledAndStaysGuarded() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres).target(BEFORE).load().migrate();
            UUID cancelled = UUID.randomUUID();
            try (Connection db = connect(postgres)) {
                RawSql.update(db, "SET session_replication_role = replica");
                RawSql.update(db, "INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, receipt_id, "
                        + "receipt_number, warehouse_id, failure_reason, status, opened_at, decided_by, decided_at, "
                        + "decision_note, closed_at, closed_by) VALUES (?, gen_random_uuid(), gen_random_uuid(), "
                        + "gen_random_uuid(), 'RR-UPG-1', gen_random_uuid(), 'REFUSED', 'CANCELLED', "
                        + "TIMESTAMPTZ '2026-11-20 10:00+07', gen_random_uuid(), NOW(), 'cancelled', NOW(), "
                        + "gen_random_uuid())", cancelled);
                RawSql.update(db, "SET session_replication_role = origin");

                flyway(postgres).load().migrate();

                assertThat(RawSql.text(db, "SELECT (goods_back_at = opened_at)::text FROM ordering.delivery_failure_case "
                        + "WHERE id = ?", cancelled)).isEqualTo("true");
                RawSql.refused(db, "the trigger is on again: a cancelled case does not change",
                        "UPDATE ordering.delivery_failure_case SET failure_note = 'x' WHERE id = ?", cancelled);
            }
        }
    }

    private static Connection connect(PostgreSQLContainer<?> postgres) throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private static org.flywaydb.core.api.configuration.FluentConfiguration flyway(PostgreSQLContainer<?> postgres) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration");
    }
}
