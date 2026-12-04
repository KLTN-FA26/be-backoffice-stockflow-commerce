package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The order amendment migration ({@code ordering_order_amendment}, flow audit 2026-12-03 §6.4) over contracts written
 * before it: every revision the customer asked to change is marked CUSTOMER_REQUEST - the only cause there was - every
 * other has none, and the new rules hold for all of them; no contract is stale; a removed order line takes its batch
 * lines with it from now on. A writer that still records the reason alone gets the customer's cause.
 */
class ContractRevisionCauseMigrationUpgradeTest {

    private static final String BEFORE = versionOf("ordering_quote_supplement");
    private static final String MIGRATION = versionOf("ordering_order_amendment");

    private static String versionOf(String description) {
        try {
            var found = new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
                    .getResources("classpath:db/migration/V*__" + description + ".sql");
            if (found.length != 1) {
                throw new IllegalStateException(found.length + " migrations named " + description);
            }
            String name = java.util.Objects.requireNonNull(found[0].getFilename());
            return name.substring(1, name.indexOf("__"));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test
    void aRevisionTheCustomerAskedToChangeIsMarkedAsTheirRequest() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                String user = RawSql.text(db, "SELECT id::text FROM identity.app_user ORDER BY id LIMIT 1");
                String asked = RawSql.text(db, """
                        SELECT r.contract_id::text FROM ordering.sales_contract_revision r
                         WHERE r.revision = 1 AND r.sent_at IS NOT NULL ORDER BY r.contract_id LIMIT 1""");
                assertThat(RawSql.update(db, """
                        UPDATE ordering.sales_contract_revision
                           SET change_request_reason = 'Please split the goods in two deliveries',
                               change_requested_at = sent_at, change_requested_by = ?::uuid
                         WHERE contract_id = ?::uuid AND revision = 1""", user, asked)).isEqualTo(1);
                long revisions = RawSql.number(db, "SELECT count(*) FROM ordering.sales_contract_revision");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.number(db, "SELECT count(*) FROM ordering.sales_contract_revision")).isEqualTo(revisions);
                assertThat(RawSql.texts(db, """
                        SELECT COALESCE(change_cause, '-') FROM ordering.sales_contract_revision
                         WHERE change_request_reason IS NOT NULL""")).containsExactly("CUSTOMER_REQUEST");
                assertThat(RawSql.number(db, "SELECT count(*) FROM ordering.sales_contract_revision "
                        + "WHERE change_request_reason IS NULL AND change_cause IS NOT NULL")).isZero();
                assertThat(RawSql.number(db, "SELECT count(*) FROM pg_constraint WHERE conname IN "
                        + "('ck_sales_contract_revision_cause', 'ck_sales_contract_content_stale') AND convalidated"))
                        .isEqualTo(2);
                assertThat(RawSql.number(db, "SELECT count(*) FROM ordering.sales_contract "
                        + "WHERE content_stale_since IS NOT NULL")).isZero();
                assertThat(RawSql.text(db, "SELECT confdeltype::text FROM pg_constraint "
                        + "WHERE conname = 'fk_delivery_batch_line_order_line'")).as("ON DELETE CASCADE").isEqualTo("c");
                assertThat(RawSql.number(db, "SELECT count(*) FROM ordering.order_amendment")).isZero();

                // A writer of the customer's request as before - the reason alone - records their cause.
                String other = RawSql.text(db, """
                        SELECT r.contract_id::text FROM ordering.sales_contract_revision r
                         WHERE r.revision = 1 AND r.sent_at IS NOT NULL AND r.contract_id <> ?::uuid
                         ORDER BY r.contract_id LIMIT 1""", asked);
                RawSql.update(db, """
                        UPDATE ordering.sales_contract_revision
                           SET change_request_reason = 'The customer wants another colour',
                               change_requested_at = sent_at, change_requested_by = ?::uuid
                         WHERE contract_id = ?::uuid AND revision = 1""", user, other);
                assertThat(RawSql.text(db, "SELECT change_cause FROM ordering.sales_contract_revision "
                        + "WHERE contract_id = ?::uuid AND revision = 1", other)).isEqualTo("CUSTOMER_REQUEST");
                RawSql.refusedBy(db, "ck_sales_contract_revision_cause", "a cause without a reason",
                        "UPDATE ordering.sales_contract_revision SET change_cause = 'SUPPLEMENT' "
                                + "WHERE change_request_reason IS NULL AND revision = 1 AND sent_at IS NOT NULL");
            }
        }
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration", "classpath:db/demo")
                .target(target)
                .load();
    }
}
