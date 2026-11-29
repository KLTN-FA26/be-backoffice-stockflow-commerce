package com.stockflow;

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
 * V20270131000400 on the real upgrade path (HOP-DONG-API-2 LE): {@code fulfillment.load_estimate} gains the delivery
 * batch an estimate loads, and {@code uk_load_estimate_current} is rebuilt from one CURRENT per source to one per
 * (source, batch), the whole order being one more key. The estimates written before it are whole-order ones: they keep
 * their status, take no batch, and the rebuilt index still refuses a second CURRENT whole-order estimate - while a
 * batch's estimate may now stand beside it.
 *
 * <p>The rows are written with triggers off ({@code session_replication_role = replica}, which skips the foreign keys
 * too): what is tested is the migration on rows the old schema accepted, and the index, which replica mode does not
 * switch off. The service's use of it is {@code LoadEstimateIntegrationTest}'s.</p>
 */
class LoadEstimateBatchMigrationUpgradeTest {

    private static final String MIGRATION = "20270131000400";
    private static final String CUSTOMER = "00000000-0000-4000-8000-00000000e0a0";
    private static final String WAREHOUSE = "00000000-0000-4000-8000-00000000e0c1";
    private static final String ORDER = "00000000-0000-4000-8000-00000000e0d1";

    @Test
    void wholeOrderEstimatesStayAndABatchEstimateMayStandBesideThem() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, versionBefore(postgres)).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.texts(db, "SELECT status || ':' || coalesce(delivery_batch_id::text, '-') || ':' "
                        + "|| coalesce(delivery_batch_seq::text, '-') FROM fulfillment.load_estimate WHERE source_id = "
                        + "?::uuid ORDER BY created_at", ORDER))
                        .as("the rows written before keep their status and are whole-order estimates")
                        .containsExactly("SUPERSEDED:-:-", "CURRENT:-:-");
                assertThat(RawSql.texts(db, "SELECT pg_get_indexdef('fulfillment.uk_load_estimate_current'::regclass)"))
                        .singleElement().asString().contains("delivery_batch_id").contains("WHERE");

                RawSql.update(db, "SET session_replication_role = replica");
                RawSql.refusedBy(db, "uk_load_estimate_current", "a second CURRENT estimate of the whole order",
                        insert(null, null), ORDER, WAREHOUSE);
                UUID batch = UUID.randomUUID();
                RawSql.update(db, insert(batch, 1), ORDER, WAREHOUSE);
                RawSql.refusedBy(db, "uk_load_estimate_current", "a second CURRENT estimate of the same batch",
                        insert(batch, 1), ORDER, WAREHOUSE);
                RawSql.update(db, insert(UUID.randomUUID(), 2), ORDER, WAREHOUSE);
                RawSql.update(db, "SET session_replication_role = origin");
                RawSql.refusedBy(db, "ck_load_estimate_batch", "a batch without its number",
                        "UPDATE fulfillment.load_estimate SET delivery_batch_seq = NULL WHERE delivery_batch_id = ?",
                        batch);
                assertThat(RawSql.number(db, "SELECT count(*) FROM fulfillment.load_estimate WHERE source_id = "
                        + "?::uuid AND status = 'CURRENT'", ORDER)).as("the whole order and two batches").isEqualTo(3);
            }
        }
    }

    private static String insert(UUID batch, Integer seq) {
        return "INSERT INTO fulfillment.load_estimate (id, source_type, source_id, warehouse_id, mode, status, "
                + "delivery_batch_id, delivery_batch_seq, created_at) VALUES (gen_random_uuid(), 'ORDER', ?::uuid, "
                + "?::uuid, 'SINGLE_TYPE', 'CURRENT', " + (batch == null ? "NULL" : "'" + batch + "'") + ", "
                + (seq == null ? "NULL" : seq) + ", NOW())";
    }

    private static void seed(Connection db) throws SQLException {
        RawSql.update(db, "SET session_replication_role = replica");
        RawSql.update(db, "INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, "
                + "total_amount, currency, placed_at, created_at, contract_signed_at) VALUES (?::uuid, 'SO-UPG-LE1', "
                + "?::uuid, gen_random_uuid(), 'CONFIRMED', 1000, 'VND', NOW(), NOW(), NOW())", ORDER, CUSTOMER);
        String estimate = "INSERT INTO fulfillment.load_estimate (id, source_type, source_id, warehouse_id, mode, "
                + "status, created_at) VALUES (gen_random_uuid(), 'ORDER', ?::uuid, ?::uuid, 'SINGLE_TYPE', ?, "
                + "?::timestamptz)";
        RawSql.update(db, estimate, ORDER, WAREHOUSE, "SUPERSEDED", "2026-11-20 08:00:00+00");
        RawSql.update(db, estimate, ORDER, WAREHOUSE, "CURRENT", "2026-11-21 08:00:00+00");
        RawSql.update(db, "SET session_replication_role = origin");
    }

    /**
     * The last migration before the one under test, read from the migrations themselves: which wave-2 migrations
     * precede it depends on what is merged (Flyway refuses a target no migration has).
     */
    private static String versionBefore(PostgreSQLContainer<?> postgres) {
        org.flywaydb.core.api.MigrationVersion migration = org.flywaydb.core.api.MigrationVersion.fromVersion(MIGRATION);
        return java.util.Arrays.stream(flyway(postgres, MIGRATION).info().all())
                .map(org.flywaydb.core.api.MigrationInfo::getVersion)
                .filter(v -> v != null && v.compareTo(migration) < 0)
                .max(Comparable::compareTo).orElseThrow().getVersion();
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
