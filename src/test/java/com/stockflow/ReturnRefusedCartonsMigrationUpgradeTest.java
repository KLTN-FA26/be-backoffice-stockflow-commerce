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
 * V20270401000200 on the real upgrade path (delivery round P7a, data design P1a D5): the cartons of every shipment's
 * return receipt written before name why they came back - FAILED_SHIPMENT, the only shipment receipt there was - and a
 * return request's cartons name nothing; the confirmed receipt's cartons stay frozen afterwards (the backfill switched
 * {@code tg_goods_receipt_return_cartons} off for its one statement only), and a source outside the two is refused.
 *
 * <p>The rows are written with triggers off ({@code session_replication_role = replica}): what is tested is the
 * migration on rows the old rules accepted, not how the application makes them.</p>
 */
class ReturnRefusedCartonsMigrationUpgradeTest {

    /** The last migration on the chain before Part 7. */
    private static final String BEFORE = "20270331000900";
    private static final String MIGRATION = "20270401000200";

    private static final String SHIPMENT_RECEIPT = "00000000-0000-4000-8000-0000000d5a01";
    private static final String REQUEST_RECEIPT = "00000000-0000-4000-8000-0000000d5a02";
    private static final String SHIPMENT_CARTON = "00000000-0000-4000-8000-0000000d5b01";
    private static final String REQUEST_CARTON = "00000000-0000-4000-8000-0000000d5b02";

    @Test
    void shipmentReceiptCartonsCameBackAsAFailedShipments() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).endsWith(MIGRATION);

                assertThat(RawSql.text(db, "SELECT source FROM procurement.goods_receipt_return_cartons "
                        + "WHERE id = ?::uuid", SHIPMENT_CARTON)).as("a shipment receipt's carton")
                        .isEqualTo("FAILED_SHIPMENT");
                assertThat(RawSql.text(db, "SELECT coalesce(source, '-') FROM procurement.goods_receipt_return_cartons "
                        + "WHERE id = ?::uuid", REQUEST_CARTON)).as("a return request's carton names no source")
                        .isEqualTo("-");
                assertThat(RawSql.text(db, "SELECT tgenabled::text FROM pg_trigger WHERE tgname = "
                        + "'tg_goods_receipt_return_cartons'")).as("the trigger is on again").isEqualTo("O");
                RawSql.refusedBy(db, "kept as they were confirmed", "a confirmed receipt's carton frozen again",
                        "UPDATE procurement.goods_receipt_return_cartons SET condition_note = 'late' WHERE id = ?::uuid",
                        SHIPMENT_CARTON);
                RawSql.update(db, "SET session_replication_role = replica");
                RawSql.refusedBy(db, "ck_goods_receipt_return_cartons_source", "a source outside the two",
                        "UPDATE procurement.goods_receipt_return_cartons SET source = 'CUSTOMER_OTHER' WHERE id = ?::uuid",
                        SHIPMENT_CARTON);
                RawSql.update(db, "SET session_replication_role = origin");
            }
        }
    }

    private static void seed(Connection db) throws SQLException {
        RawSql.update(db, "SET session_replication_role = replica");
        String receipt = "INSERT INTO procurement.goods_receipts (id, receipt_number, warehouse_id, status, received_at, "
                + "received_by, receipt_type, customer_order_id, return_shipment_id, return_request_id, "
                + "quarantine_location_id, confirmed_at, confirmed_by, closed_at) VALUES (?::uuid, ?, gen_random_uuid(), "
                + "'CLOSED', NOW(), gen_random_uuid(), 'RETURN', gen_random_uuid(), %s, %s, gen_random_uuid(), NOW(), "
                + "gen_random_uuid(), NOW())";
        RawSql.update(db, receipt.formatted("gen_random_uuid()", "NULL"), SHIPMENT_RECEIPT, "GR-UPG-D5-1");
        RawSql.update(db, receipt.formatted("NULL", "gen_random_uuid()"), REQUEST_RECEIPT, "GR-UPG-D5-2");
        String carton = "INSERT INTO procurement.goods_receipt_return_cartons (id, receipt_id, stock_package_id, lpn, "
                + "sku, quantity, counted_qty, stock_entered, counted_by, scanned_by) VALUES (?::uuid, ?::uuid, "
                + "gen_random_uuid(), ?, 'SKU-UPG-D5', 4, 4, TRUE, gen_random_uuid(), gen_random_uuid())";
        RawSql.update(db, carton, SHIPMENT_CARTON, SHIPMENT_RECEIPT, "LPN-UPG-D5-1");
        RawSql.update(db, carton, REQUEST_CARTON, REQUEST_RECEIPT, "LPN-UPG-D5-2");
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
