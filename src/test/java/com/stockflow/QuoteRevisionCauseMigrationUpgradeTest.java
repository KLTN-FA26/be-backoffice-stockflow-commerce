package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The quote withdrawal migration ({@code ordering_quote_withdrawal}, flow audit 2026-12-03 §5) over quotes written
 * before it: a draft the customer had been sent - before it, only ever reopened after the customer asked for changes -
 * is marked CUSTOMER_CHANGES, every other quote has no cause, and the new rule holds for all of them.
 */
class QuoteRevisionCauseMigrationUpgradeTest {

    private static final String BEFORE = versionOf("ordering_quote_project");
    private static final String MIGRATION = versionOf("ordering_quote_withdrawal");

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
    void aDraftTheCustomerWasSentIsMarkedAsAskedForChanges() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                String customer = RawSql.text(db, "SELECT id::text FROM customer.customer ORDER BY id LIMIT 1");
                String user = RawSql.text(db, "SELECT id::text FROM identity.app_user ORDER BY id LIMIT 1");
                String insert = """
                        INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, revision,
                                                    valid_until, sent_at, sent_by, legacy_no_project)
                        VALUES (md5(?)::uuid, ?, gen_random_uuid(), ?::uuid, ?, ?, NOW() + interval '7 days',
                                CASE WHEN ? THEN NOW() END, CASE WHEN ? THEN ?::uuid END, true)""";
                RawSql.update(db, insert, "rc:reopened", "QT-RC-reopened", customer, "DRAFT", 2, true, true, user);
                RawSql.update(db, insert, "rc:new", "QT-RC-new", customer, "DRAFT", 1, false, false, user);
                RawSql.update(db, insert, "rc:sent", "QT-RC-sent", customer, "SENT", 1, true, true, user);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.texts(db, """
                        SELECT quote_number || ':' || COALESCE(revision_cause, '-') || ':' || COALESCE(revision_note, '-')
                          FROM ordering.quote WHERE quote_number LIKE 'QT-RC-%' ORDER BY quote_number"""))
                        .containsExactly("QT-RC-new:-:-", "QT-RC-reopened:CUSTOMER_CHANGES:-", "QT-RC-sent:-:-");
                assertThat(RawSql.number(db, "SELECT count(*) FROM pg_constraint "
                        + "WHERE conname = 'ck_quote_revision_cause' AND convalidated")).isEqualTo(1);
                // The reopened draft moves on as before, its cause cleared with it.
                assertThat(RawSql.update(db, "UPDATE ordering.quote SET status = 'CANCELLED', revision_cause = NULL, "
                        + "cancellation_reason = 'Khach chon noi khac' WHERE id = md5('rc:reopened')::uuid"))
                        .isEqualTo(1);
                RawSql.refusedBy(db, "ck_quote_revision_cause", "a sent quote back to draft with no cause",
                        "UPDATE ordering.quote SET status = 'DRAFT' WHERE id = md5('rc:sent')::uuid");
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
