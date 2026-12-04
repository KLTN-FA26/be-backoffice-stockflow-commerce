package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The quote project migration ({@code ordering_quote_project}, flow audit 2026-12-03 §2, decision 9.5) over quotes
 * written before it: a quote whose every line - a customer SKU, or a pre-4B-2 blank line with its design snapshot -
 * resolves to one project of its own customer gets that project; a quote of several projects, of another customer's
 * project, or with no line at all is legacy, and every rule the migration adds holds for what it left.
 */
class QuoteProjectMigrationUpgradeTest {

    private static final String MIGRATION = versionOf("ordering_quote_project");
    /**
     * The newest migration below {@link #MIGRATION}, whatever it is: a merge of develop brings migrations versioned
     * before this branch's, and a fixed name here would leave one of them to run with the migration under test.
     */
    private static final String BEFORE = versionBefore(MIGRATION);

    private static String versionBefore(String version) {
        try {
            var target = org.flywaydb.core.api.MigrationVersion.fromVersion(version);
            return java.util.Arrays.stream(new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
                            .getResources("classpath:db/migration/V*__*.sql"))
                    .map(r -> java.util.Objects.requireNonNull(r.getFilename()))
                    .map(name -> org.flywaydb.core.api.MigrationVersion.fromVersion(
                            name.substring(1, name.indexOf("__"))))
                    .filter(v -> v.compareTo(target) < 0)
                    .max(java.util.Comparator.naturalOrder())
                    .map(org.flywaydb.core.api.MigrationVersion::getVersion)
                    .orElseThrow(() -> new IllegalStateException("No migration before " + version));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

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
    void aQuoteOfOneProjectOfItsCustomerGetsItAndAnyOtherIsLegacy() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                // Two SKUs of one demo customer, each with a carton unit; the second one's design moved to a second
                // project of the same customer, so a quote naming both spans two projects.
                RawSql.update(db, """
                        CREATE TEMP TABLE up AS
                        SELECT cs.sku, cs.customer_id, cs.design_snapshot_id AS snapshot, d.id AS draft,
                               d.project_id AS project, u.id AS unit, u.factor,
                               row_number() OVER (PARTITION BY cs.customer_id ORDER BY cs.sku) AS n
                          FROM product.customer_skus cs
                          JOIN design.design_snapshot s ON s.id = cs.design_snapshot_id
                          JOIN design.design_draft d ON d.id = s.draft_id
                          JOIN design.design_project p ON p.id = d.project_id AND p.customer_id = cs.customer_id
                          JOIN LATERAL (SELECT u.id, u.factor FROM inventory.uom_conversions u
                                         WHERE u.variant_id = cs.variant_id AND u.active AND u.factor > 1
                                         ORDER BY u.id LIMIT 1) u ON true""");
                String customer = RawSql.text(db, "SELECT customer_id::text FROM up WHERE n = 2 ORDER BY customer_id "
                        + "LIMIT 1");
                assertThat(customer).as("the demo seed has a customer with two SKUs in a project").isNotNull();
                RawSql.update(db, "DELETE FROM up WHERE customer_id <> ?::uuid OR n > 2", customer);
                String home = RawSql.text(db, "SELECT project::text FROM up WHERE n = 1");
                String stranger = RawSql.text(db, "SELECT id::text FROM customer.customer WHERE id <> ?::uuid "
                        + "ORDER BY id LIMIT 1", customer);
                RawSql.update(db, "SET session_replication_role = replica");
                RawSql.update(db, """
                        INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                        SELECT md5('up:second')::uuid, p.customer_id, p.owner_user_id, 'Second', 'ACTIVE', NOW()
                          FROM design.design_project p WHERE p.id = ?::uuid""", home);
                RawSql.update(db, "UPDATE design.design_draft SET project_id = md5('up:second')::uuid "
                        + "WHERE id = (SELECT draft FROM up WHERE n = 2)");
                for (String[] q : new String[][] {{"one", customer}, {"blank", customer}, {"two", customer},
                        {"none", customer}, {"foreign", stranger}}) {
                    RawSql.update(db, """
                            INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until)
                            VALUES (md5(?)::uuid, ?, gen_random_uuid(), ?::uuid, 'DRAFT', NOW() + interval '7 days')""",
                            "up:" + q[0], "QT-UP-" + q[0], q[1]);
                }
                String line = """
                        INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons,
                                                         units_per_carton)
                        SELECT gen_random_uuid(), md5(?)::uuid, ?, sku, unit, 10, factor FROM up WHERE n = ?""";
                RawSql.update(db, line, "up:one", 1, 1);
                RawSql.update(db, line, "up:two", 1, 1);
                RawSql.update(db, line, "up:two", 2, 2);
                RawSql.update(db, line, "up:foreign", 1, 1);
                RawSql.update(db, """
                        INSERT INTO ordering.quote_line (id, quote_id, line_no, blank_sku, design_snapshot_id, quantity)
                        SELECT gen_random_uuid(), md5('up:blank')::uuid, 1, 'BLANK-UP', snapshot, 1000
                          FROM up WHERE n = 1""");
                RawSql.update(db, "SET session_replication_role = origin");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.texts(db, """
                        SELECT quote_number || ':' || COALESCE(project_id::text, '-') || ':' || legacy_no_project
                          FROM ordering.quote WHERE quote_number LIKE 'QT-UP-%' ORDER BY quote_number"""))
                        .containsExactly("QT-UP-blank:" + home + ":false", "QT-UP-foreign:-:true",
                                "QT-UP-none:-:true", "QT-UP-one:" + home + ":false", "QT-UP-two:-:true");
                assertThat(RawSql.number(db, "SELECT count(*) FROM ordering.quote "
                        + "WHERE project_id IS NULL AND NOT legacy_no_project")).isZero();
                assertThat(RawSql.number(db, "SELECT count(*) FROM pg_constraint "
                        + "WHERE conname IN ('ck_quote_project', 'fk_quote_project') AND convalidated")).isEqualTo(2);
                // What the migration bound passes its own triggers: the quote still moves; a line of another project
                // is refused.
                assertThat(RawSql.update(db, "UPDATE ordering.quote SET terms = 'still edited' "
                        + "WHERE id = md5('up:one')::uuid")).isEqualTo(1);
                RawSql.refusedBy(db, "tg_quote_line_in_project", "a line of another project", line, "up:one", 2, 2);
                // A legacy draft is bound once, to a project its lines are in.
                RawSql.refusedBy(db, "tg_quote_project_lines", "a project its lines are not in",
                        "UPDATE ordering.quote SET project_id = ?::uuid "
                        + "WHERE id = md5('up:two')::uuid", home);
                assertThat(RawSql.update(db, "UPDATE ordering.quote SET project_id = ?::uuid "
                        + "WHERE id = md5('up:none')::uuid", home)).isEqualTo(1);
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
