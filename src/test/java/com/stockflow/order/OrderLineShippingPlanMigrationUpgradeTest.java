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
 * V20270301000500 on the real upgrade path: an order line converted from a quote takes the quote line's delivery split
 * and shipping surcharge (flow audit 2026-12-03 §6.2), because a supplementary quote rebuilds the order's shipping on
 * the lines it leaves alone. A line the backfill cannot match - its quote line splits a different count, or the order
 * came from no quote - keeps NULL rather than a plan that is not the one accepted. The rows are written with triggers
 * off, as the application wrote them before; what the trigger and the CHECKs refuse afterwards is {@code tools/db/qa/
 * 99_order_line_frozen.sql}'s.
 */
class OrderLineShippingPlanMigrationUpgradeTest {

    private static final String BEFORE = "20270301000400";
    private static final String MIGRATION = "20270301000500";

    @Test
    void aConvertedLineTakesItsQuoteLinesPlanAndAnUnmatchedLineKeepsNone() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            UUID matched;
            UUID otherCount;
            UUID noQuote;
            try (Connection db = connect(postgres)) {
                RawSql.update(db, "SET session_replication_role = replica");
                UUID customer = UUID.randomUUID();
                RawSql.update(db, "INSERT INTO customer.customer (id, full_name, email, status, created_at) "
                        + "VALUES (?, 'Upgrade', ?, 'ACTIVE', NOW())", customer, "upg-" + customer + "@example.com");
                UUID converted = order(db, customer, "SO-UPG-1");
                UUID quote = UUID.randomUUID();
                RawSql.update(db, "INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, "
                        + "valid_until, converted_order_id, converted_at, sent_at, sent_by, responded_at, responded_by, "
                        + "legacy_no_project) VALUES (?, 'QT-UPG-1', gen_random_uuid(), ?, 'CONVERTED', NOW() + interval "
                        + "'7 days', ?, NOW(), NOW(), gen_random_uuid(), NOW(), gen_random_uuid(), TRUE)", quote, customer,
                        converted);
                quoteLine(db, quote, 1, "UPG-CUP-A", 10, "ARRAY[6,4]", 25000);
                quoteLine(db, quote, 2, "UPG-CUP-B", 8, "ARRAY[8]", 30000);
                matched = line(db, converted, "upg-cup-a", 10);
                otherCount = line(db, converted, "UPG-CUP-B", 5);
                noQuote = line(db, order(db, customer, "SO-UPG-2"), "UPG-CUP-A", 10);
                RawSql.update(db, "SET session_replication_role = origin");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.texts(db, "SELECT batch_cartons::text || ' ' || shipping_surcharge_per_carton::int "
                        + "FROM ordering.order_line WHERE id = ?::uuid", matched))
                        .as("the quote line of the same SKU, whatever its case").containsExactly("{6,4} 25000");
                assertThat(RawSql.number(db, "SELECT count(*) FROM ordering.order_line WHERE id IN (?::uuid, ?::uuid) "
                        + "AND batch_cartons IS NULL AND shipping_surcharge_per_carton IS NULL", otherCount, noQuote))
                        .as("a split of another count, and an order from no quote, keep none").isEqualTo(2);
            }
        }
    }

    private static UUID order(Connection db, UUID customer, String number) throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, "
                + "total_amount, currency, placed_at, created_at, contract_signed_at) VALUES (?, ?, ?, "
                + "gen_random_uuid(), 'CONFIRMED', 1000000, 'VND', NOW(), NOW(), NOW())", id, number, customer);
        return id;
    }

    private static void quoteLine(Connection db, UUID quote, int no, String sku, int cartons, String split,
                                  int surcharge) throws SQLException {
        RawSql.update(db, "INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, "
                + "units_per_carton, batch_cartons, shipping_surcharge_per_carton) VALUES (gen_random_uuid(), ?, ?, ?, "
                + "gen_random_uuid(), ?, 100, " + split + ", ?)", quote, no, sku, cartons, surcharge);
    }

    private static UUID line(Connection db, UUID order, String sku, int cartons) throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency, "
                + "uom_conversion_id, cartons, units_per_carton) VALUES (?, ?, ?, ?, 1000, 'VND', gen_random_uuid(), ?, "
                + "100)", id, order, sku, cartons * 100, cartons);
        return id;
    }

    private static Connection connect(PostgreSQLContainer<?> postgres) throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
