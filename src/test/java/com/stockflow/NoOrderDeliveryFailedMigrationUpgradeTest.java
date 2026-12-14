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
 * V20270402001000 on the real upgrade path (P9; kltn-docs 17 §5.1, GT-9, GT-34): a failed delivery is no order status any
 * more. An order still DELIVERY_FAILED moves to where its shipments put it - SHIPPED with every unit in a shipment (or
 * handed over whole), PARTIALLY_FULFILLED when it owes units no shipment holds - its failure reason cleared, a history
 * row saying why; no edge leads into DELIVERY_FAILED any more. Run twice, it changes nothing more.
 *
 * <p>The rows are written with triggers off ({@code session_replication_role = replica}): what is tested is the
 * migration on rows the old rules accepted, not how the application makes them.</p>
 */
class NoOrderDeliveryFailedMigrationUpgradeTest {

    private static final String BEFORE = "20270402000900";
    private static final String MIGRATION = "20270402001000";

    private static final String CUSTOMER = "00000000-0000-4000-8000-0000000990cc";
    private static final String IN_SHIPMENTS = "00000000-0000-4000-8000-000000099001";
    private static final String OWES_UNITS = "00000000-0000-4000-8000-000000099002";
    private static final String WHOLE = "00000000-0000-4000-8000-000000099003";

    @Test
    void ordersStillDeliveryFailedFollowTheirShipments() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).endsWith(MIGRATION);

                assertThat(statusOf(db, IN_SHIPMENTS)).as("every unit in a shipment").isEqualTo("SHIPPED:-");
                assertThat(statusOf(db, OWES_UNITS)).as("units no shipment holds")
                        .isEqualTo("PARTIALLY_FULFILLED:-");
                assertThat(statusOf(db, WHOLE)).as("handed over whole").isEqualTo("SHIPPED:-");
                assertThat(RawSql.text(db, "SELECT count(*)::text FROM ordering.order_status_history WHERE "
                        + "from_status = 'DELIVERY_FAILED' AND reason LIKE 'DELIVERY_FAILED_RETIRED%'")).isEqualTo("3");
                assertThat(RawSql.text(db, "SELECT count(*)::text FROM ordering.customer_order WHERE "
                        + "status = 'DELIVERY_FAILED'")).as("no order DELIVERY_FAILED").isEqualTo("0");
                assertThat(RawSql.text(db, "SELECT count(*)::text FROM ordering.order_status_transition WHERE "
                        + "to_status = 'DELIVERY_FAILED'")).as("no edge into it").isEqualTo("0");
                assertThat(RawSql.text(db, "SELECT count(*)::text FROM ordering.order_status_transition WHERE "
                        + "(from_status, to_status) IN (('SHIPPED', 'RETURNED'), ('RETURN_REQUESTED', 'SHIPPED'), "
                        + "('RETURNED', 'SHIPPED'), ('DELIVERY_FAILED', 'SHIPPED'))")).isEqualTo("4");

                flyway(postgres, MIGRATION).migrate();
                assertThat(RawSql.text(db, "SELECT count(*)::text FROM ordering.order_status_history WHERE "
                        + "from_status = 'DELIVERY_FAILED'")).as("run twice, nothing more").isEqualTo("3");
            }
        }
    }

    private static String statusOf(Connection db, String orderId) throws SQLException {
        return RawSql.text(db, "SELECT status || ':' || coalesce(delivery_failure_reason, '-') FROM "
                + "ordering.customer_order WHERE id = ?::uuid", orderId);
    }

    private static void seed(Connection db) throws SQLException {
        RawSql.update(db, "SET session_replication_role = replica");
        RawSql.update(db, "INSERT INTO customer.customer (id, full_name, email, status, created_at) VALUES (?::uuid, "
                + "'Upgrade P9', 'upgrade-p9-customer@example.com', 'ACTIVE', NOW())", CUSTOMER);
        int number = 990101;
        for (String order : new String[] {IN_SHIPMENTS, OWES_UNITS, WHOLE}) {
            RawSql.update(db, "INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, "
                    + "total_amount, currency, placed_at, created_at, shipped_at, delivery_failure_reason) "
                    + "VALUES (?::uuid, ?, ?::uuid, gen_random_uuid(), 'DELIVERY_FAILED', 1000, 'VND', NOW(), NOW(), "
                    + "NOW(), 'REFUSED')", order, "SO-20270402-" + number++, CUSTOMER);
        }
        // Ten units on a line of each order with shipments: one shipment carries all ten, failed and pending; the other
        // order's failed shipment carries ten as well, but its units were received back for Sales (owed again).
        for (String order : new String[] {IN_SHIPMENTS, OWES_UNITS}) {
            // Same 36-character shape as the order id: its last group's 9th-10th digits replaced, so each id is distinct.
            String line = order.substring(0, 32) + "11" + order.substring(34);
            String shipment = order.substring(0, 32) + "22" + order.substring(34);
            RawSql.update(db, "INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency) "
                    + "VALUES (?::uuid, ?::uuid, 'UPG-P9', 10, 100, 'VND')", line, order);
            RawSql.update(db, "INSERT INTO ordering.order_shipment (id, order_id, status, amount, handed_over_at, "
                    + "outcome_at, failure_reason, units_closed_at, path_fixed_at) VALUES (?::uuid, ?::uuid, "
                    + "'DELIVERY_FAILED', 1000, NOW(), NOW(), 'REFUSED', ?::timestamptz, ?::timestamptz)", shipment,
                    order, order.equals(OWES_UNITS) ? "2027-04-02T00:00:00Z" : null,
                    order.equals(OWES_UNITS) ? "2027-04-02T00:00:00Z" : null);
            RawSql.update(db, "INSERT INTO ordering.order_shipment_line (shipment_id, order_line_id, quantity) VALUES "
                    + "(?::uuid, ?::uuid, 10)", shipment, line);
        }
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
