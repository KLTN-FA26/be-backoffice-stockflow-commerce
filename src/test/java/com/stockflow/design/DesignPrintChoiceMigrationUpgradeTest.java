package com.stockflow.design;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V20270411000100-000300 on the real upgrade path (design-3d-print migrations 2-A, 2-B, 2-C): the print choice added
 * to designs and snapshots, the demo designs filled in, then required. Over the demo seed every approved design and its
 * snapshot come out printed by screen on one side in two colours, with the rule frozen; over a database holding a
 * submitted design nobody filled in, 2-C stops and names it (QD-1: rebuild). That a new row cannot lack them is
 * {@code tools/db/qa/99_design_print_choice.sql}'s, which runs after the migrations.
 */
class DesignPrintChoiceMigrationUpgradeTest {

    private static final String BEFORE = "20270410000300";
    private static final String COLUMNS_ADDED = "20270411000100";
    private static final String REQUIRED = "20270411000300";

    @Test
    void theDemoDesignsAreFilledInAndTheChoiceIsRequiredAfter() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, COLUMNS_ADDED, "classpath:db/migration", "classpath:db/demo").migrate();
            try (Connection db = connect(postgres)) {
                long approved = RawSql.number(db, "SELECT count(*) FROM design.design_draft WHERE status = 'APPROVED' "
                        + "AND template_id IS NOT NULL");
                assertThat(approved).as("the demo seed holds approved designs on a template").isPositive();
                assertThat(RawSql.number(db, "SELECT count(*) FROM design.design_draft WHERE print_method_code IS NULL "
                        + "AND status = 'APPROVED' AND template_id IS NOT NULL")).isEqualTo(approved);

                var result = flyway(postgres, REQUIRED, "classpath:db/migration", "classpath:db/demo").migrate();
                assertThat(result.migrations).extracting(m -> m.version)
                        .containsExactly("20270411000200", REQUIRED);

                assertThat(RawSql.number(db, "SELECT count(*) FROM design.design_draft WHERE status = 'APPROVED' "
                        + "AND template_id IS NOT NULL AND print_method_code = 'SCREEN' AND print_layout = 'ONE_SIDE' "
                        + "AND counted_colours = 2 AND review_flags = '[]'::jsonb"))
                        .as("every approved demo design printed by screen, one side, two colours").isEqualTo(approved);
                assertThat(RawSql.number(db, "SELECT count(*) FROM design.design_snapshot s WHERE "
                        + "s.print_method_code <> 'SCREEN' OR s.colour_count <> 2 OR s.plate_count <> 2 "
                        + "OR s.over_limit_reason IS NOT NULL OR s.print_rule ->> 'productTypeCode' <> 'CUP_PAPER_WHITE' "
                        + "OR (s.print_rule ->> 'maxColours')::int < 2"))
                        .as("every snapshot freezes the paper cup's screen rule").isZero();
                assertThat(RawSql.number(db, "SELECT count(*) FROM design.design_review_round_design "
                        + "WHERE sales_outcome IS NULL")).as("every round row already handled by Sales").isZero();

                RawSql.refusedBy(db, "ck_design_draft_print_submitted", "an approved design losing its print choice",
                        "UPDATE design.design_draft SET print_method_code = NULL, print_layout = NULL "
                                + "WHERE status = 'APPROVED' AND template_id IS NOT NULL");
                RawSql.refusedBy(db, "print_rule", "a snapshot with no frozen rule",
                        "INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, "
                                + "artifact_manifest, created_at, print_method_code, print_layout, colour_count, "
                                + "plate_count) SELECT gen_random_uuid(), draft_id, checksum, artifact_url, NOW(), "
                                + "artifact_manifest, NOW(), 'SCREEN', 'ONE_SIDE', 2, 2 FROM design.design_snapshot "
                                + "LIMIT 1");
            }
        }
    }

    @Test
    void withoutTheDemoADatabaseOfDraftsPassesAndASubmittedDesignNobodyFilledInStopsIt() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE, "classpath:db/migration").migrate();
            UUID submitted;
            try (Connection db = connect(postgres)) {
                RawSql.update(db, "SET session_replication_role = replica");
                UUID owner = user(db);
                UUID customer = customer(db, owner);
                UUID project = project(db, customer, owner);
                // Passes: a draft on a template, not chosen yet, and a design of the form before the studio.
                design(db, customer, owner, project, "DRAFT", UUID.randomUUID());
                design(db, customer, owner, project, "PENDING_REVIEW", null);
                submitted = design(db, customer, owner, project, "PENDING_REVIEW", UUID.randomUUID());
                RawSql.update(db, "SET session_replication_role = origin");

                flyway(postgres, COLUMNS_ADDED, "classpath:db/migration").migrate();
                assertThat(RawSql.number(db, "SELECT count(*) FROM design.design_draft "
                        + "WHERE print_method_code IS NOT NULL OR counted_colours IS NOT NULL"))
                        .as("2-A only adds the columns").isZero();
            }
            assertThatThrownBy(() -> flyway(postgres, REQUIRED, "classpath:db/migration").migrate())
                    .isInstanceOf(FlywayException.class).hasMessageContaining(submitted.toString());

            try (Connection db = connect(postgres)) {
                RawSql.update(db, "UPDATE design.design_draft SET status = 'DRAFT', review_requested_at = NULL "
                        + "WHERE id = ?::uuid", submitted);
            }
            var result = flyway(postgres, REQUIRED, "classpath:db/migration").migrate();
            assertThat(result.migrations).extracting(m -> m.version).containsExactly(REQUIRED);
        }
    }

    private static UUID user(Connection db) throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO identity.app_user (id, username, email, password_hash, status, created_at) "
                + "VALUES (?, ?, ?, '!test-no-login', 'ACTIVE', NOW())", id, "upg-" + id, "upg-" + id + "@example.com");
        return id;
    }

    private static UUID customer(Connection db, UUID account) throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO customer.customer (id, user_id, full_name, email, status, created_at) "
                + "VALUES (?, ?, 'Upgrade', ?, 'ACTIVE', NOW())", id, account, "upg-" + id + "@example.com");
        return id;
    }

    private static UUID project(Connection db, UUID customer, UUID owner) throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, "
                + "created_at) VALUES (?, ?, ?, 'Bộ nhận diện', 'ACTIVE', NOW())", id, customer, owner);
        return id;
    }

    /** A design written with triggers off, as the rules before 2-A accepted it; {@code template} null = no template. */
    private static UUID design(Connection db, UUID customer, UUID owner, UUID project, String status, UUID template)
            throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, "
                + "created_at, current_artifacts, project_id, template_id, template_code, variant_id, sku, "
                + "review_requested_at) VALUES (?, ?, gen_random_uuid(), ?, ?, NOW(), '{}'::jsonb, ?, ?, ?, ?, ?, "
                + ("PENDING_REVIEW".equals(status) ? "NOW()" : "NULL") + ")", id, customer, owner, status, project,
                template, template == null ? null : "STD", template == null ? null : UUID.randomUUID(),
                template == null ? null : "SKU-UPG");
        return id;
    }

    private static Connection connect(PostgreSQLContainer<?> postgres) throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target, String... locations) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations(locations)
                .target(target)
                .load();
    }
}
