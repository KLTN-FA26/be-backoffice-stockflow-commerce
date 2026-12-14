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
 * V20270401001100 on the real upgrade path (owner decision 12/12/2026, kltn-docs 17 BR-42, GT-9): an order held for a
 * failed delivery is let go - back to the status it was held from, its DELIVERY_FAILED hold row resolved, a history row
 * saying why - and a hold of another reason the failure had suspended holds it again. Run twice, it changes nothing
 * more.
 *
 * <p>The rows are written with triggers off ({@code session_replication_role = replica}): what is tested is the
 * migration on rows the old rules accepted, not how the application makes them.</p>
 */
class NoHoldAtDeliveryFailureMigrationUpgradeTest {

    private static final String BEFORE = "20270401001000";
    private static final String MIGRATION = "20270401001100";

    private static final String USER = "00000000-0000-4000-8000-00000011c0aa";
    private static final String CUSTOMER = "00000000-0000-4000-8000-00000011c0cc";
    private static final String HELD = "00000000-0000-4000-8000-00000011c001";
    private static final String HELD_OVER_ANOTHER = "00000000-0000-4000-8000-00000011c002";

    @Test
    void ordersHeldForAFailedDeliveryAreLetGo() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).endsWith(MIGRATION);

                assertThat(RawSql.text(db, "SELECT status || ':' || coalesce(hold_reason, '-') FROM "
                        + "ordering.customer_order WHERE id = ?::uuid", HELD)).as("back to where it was held from")
                        .isEqualTo("PARTIALLY_FULFILLED:-");
                assertThat(RawSql.text(db, "SELECT count(*)::text FROM ordering.order_hold WHERE order_id = ?::uuid "
                        + "AND reason = 'DELIVERY_FAILED' AND resolved_at IS NULL", HELD)).isEqualTo("0");
                assertThat(RawSql.text(db, "SELECT count(*)::text FROM ordering.order_status_history WHERE "
                        + "order_id = ?::uuid AND from_status = 'ON_HOLD' AND to_status = 'PARTIALLY_FULFILLED'", HELD))
                        .isEqualTo("1");
                assertThat(RawSql.text(db, "SELECT status || ':' || hold_reason || ':' || status_before_hold FROM "
                        + "ordering.customer_order WHERE id = ?::uuid", HELD_OVER_ANOTHER))
                        .as("the hold it suspended holds it again").isEqualTo("ON_HOLD:CUSTOMER:PARTIALLY_FULFILLED");
                assertThat(RawSql.text(db, "SELECT count(*)::text FROM ordering.order_hold WHERE order_id = ?::uuid "
                        + "AND reason = 'CUSTOMER' AND resolved_at IS NULL AND suspended_at IS NULL",
                        HELD_OVER_ANOTHER)).isEqualTo("1");
                assertThat(RawSql.text(db, "SELECT count(*)::text FROM ordering.customer_order WHERE "
                        + "hold_reason = 'DELIVERY_FAILED'")).as("no order held for a failed delivery").isEqualTo("0");
            }
        }
    }

    private static void seed(Connection db) throws SQLException {
        RawSql.update(db, "SET session_replication_role = replica");
        RawSql.update(db, "INSERT INTO identity.app_user (id, username, email, status, created_at) VALUES (?::uuid, "
                + "'upgrade-p7c', 'upgrade-p7c@example.com', 'ACTIVE', NOW())", USER);
        // A real customer: the migration writes each order row twice in one transaction, and PostgreSQL checks a
        // foreign key again on the second write of a row the same transaction wrote, unchanged key or not.
        RawSql.update(db, "INSERT INTO customer.customer (id, full_name, email, status, created_at) VALUES (?::uuid, "
                + "'Upgrade P7c', 'upgrade-p7c-customer@example.com', 'ACTIVE', NOW())", CUSTOMER);
        int number = 990001;
        for (String order : new String[] {HELD, HELD_OVER_ANOTHER}) {
            RawSql.update(db, "INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, "
                    + "total_amount, currency, placed_at, created_at, hold_reason, status_before_hold, hold_note) "
                    + "VALUES (?::uuid, ?, ?::uuid, gen_random_uuid(), "
                    + "'ON_HOLD', 1000, 'VND', NOW(), NOW(), 'DELIVERY_FAILED', 'PARTIALLY_FULFILLED', 'REFUSED')",
                    order, "SO-20270401-" + number++, CUSTOMER);
            RawSql.update(db, "INSERT INTO ordering.order_hold (id, order_id, reason, raised_at, created_at, note, "
                    + "raised_by) VALUES (gen_random_uuid(), ?::uuid, 'DELIVERY_FAILED', NOW(), NOW(), 'REFUSED', "
                    + "?::uuid)", order, USER);
        }
        RawSql.update(db, "INSERT INTO ordering.order_hold (id, order_id, reason, raised_at, created_at, note, raised_by, "
                + "suspended_at) VALUES (gen_random_uuid(), ?::uuid, 'CUSTOMER', NOW() - INTERVAL '1 day', NOW(), "
                + "'khách hẹn', ?::uuid, NOW())", HELD_OVER_ANOTHER, USER);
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
