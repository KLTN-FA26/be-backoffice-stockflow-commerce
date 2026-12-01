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
 * V20270203000100 on the real upgrade path: every design is in a design project (kltn-docs 12 BR-23.1). The designs a
 * database holds standing alone - started while a project was optional (PR #481), or archived before then - are put
 * into a project of their customer before {@code project_id} becomes NOT NULL, and the last open one made for a customer
 * becomes their default project (BR-23.2, at most one per customer). The rows are written with triggers off,
 * as the old rules accepted them; that a new design cannot stand alone is {@code tools/db/qa/
 * 99_design_draft_project_required.sql}'s, which runs after the migration.
 */
class DesignDraftProjectRequiredMigrationUpgradeTest {

    private static final String BEFORE = "20270202000800";
    private static final String MIGRATION = "20270203000100";
    private static final String UNFILED = "Thiết kế của tôi";

    @Test
    void aDesignStandingAloneIsPutIntoAProjectOfItsCustomerAndNoneCanStandAloneAfter() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = connect(postgres)) {
                RawSql.update(db, "SET session_replication_role = replica");
                // A customer with its account, 21 designs alone (one more than a project holds, B42), one archived
                // alone, and one already in a project of theirs.
                UUID owner = user(db);
                UUID customer = customer(db, owner);
                UUID theirProject = project(db, customer, owner, "Bộ nhận diện");
                for (int i = 0; i < 21; i++) {
                    design(db, customer, owner, "DRAFT", null);
                }
                UUID archived = design(db, customer, owner, "ARCHIVED", null);
                UUID filed = design(db, customer, owner, "DRAFT", theirProject);
                // A customer with no account: its design, with no owner either, goes to whoever owns their project.
                UUID staff = user(db);
                UUID noAccount = customer(db, null);
                project(db, noAccount, staff, "Dự án của nhân viên");
                UUID ownerless = design(db, noAccount, null, "DRAFT", null);
                // A customer whose only design alone is archived: its project is closed from the start.
                UUID quiet = user(db);
                UUID quietCustomer = customer(db, quiet);
                design(db, quietCustomer, quiet, "ARCHIVED", null);
                RawSql.update(db, "SET session_replication_role = origin");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.number(db, "SELECT count(*) FROM design.design_draft WHERE project_id IS NULL"))
                        .as("no design stands alone").isZero();
                assertThat(RawSql.numbersByText(db, "SELECT p.name, count(*) FROM design.design_draft d "
                        + "JOIN design.design_project p ON p.id = d.project_id WHERE d.customer_id = ?::uuid "
                        + "GROUP BY p.name", customer))
                        .as("20 open designs to a project, the archived one in the first, the filed one where it was")
                        .containsEntry(UNFILED, 21L).containsEntry(UNFILED + " 2", 1L).containsEntry("Bộ nhận diện", 1L);
                assertThat(RawSql.texts(db, "SELECT p.name FROM design.design_draft d JOIN design.design_project p "
                        + "ON p.id = d.project_id WHERE d.id = ?::uuid", archived)).containsExactly(UNFILED);
                assertThat(RawSql.texts(db, "SELECT project_id::text FROM design.design_draft WHERE id = ?::uuid",
                        filed)).containsExactly(theirProject.toString());
                assertThat(RawSql.texts(db, "SELECT p.owner_user_id::text || ':' || p.status FROM design.design_draft d "
                        + "JOIN design.design_project p ON p.id = d.project_id WHERE d.id = ?::uuid", ownerless))
                        .as("owned by the owner of the customer's other project").containsExactly(staff + ":ACTIVE");
                assertThat(RawSql.texts(db, "SELECT p.status || ':' || p.is_default FROM design.design_project p "
                        + "WHERE p.customer_id = ?::uuid", quietCustomer)).as("only archived designs: closed, no default")
                        .containsExactly("ARCHIVED:false");
                assertThat(RawSql.texts(db, "SELECT name FROM design.design_project WHERE customer_id = ?::uuid AND "
                        + "is_default", customer)).as("the default is the one with room").containsExactly(UNFILED + " 2");
                assertThat(RawSql.texts(db, "SELECT p.is_default::text FROM design.design_draft d JOIN "
                        + "design.design_project p ON p.id = d.project_id WHERE d.id = ?::uuid", ownerless))
                        .containsExactly("true");
                RawSql.refusedBy(db, "uk_design_project_default", "a second default of a customer",
                        "UPDATE design.design_project SET is_default = TRUE WHERE customer_id = ?::uuid", customer);
                // The history says what the application would.
                assertThat(RawSql.number(db, "SELECT count(*) FROM design.design_decision WHERE decision = "
                        + "'ADDED_TO_PROJECT'")).isEqualTo(24);
                assertThat(RawSql.number(db, "SELECT count(*) FROM design.design_project_event WHERE event = "
                        + "'PROJECT_CREATED'")).isEqualTo(4);

                RawSql.refusedBy(db, "project_id", "a design with no project after the migration",
                        "INSERT INTO design.design_draft (id, customer_id, product_id, status, created_at, "
                                + "current_artifacts) VALUES (gen_random_uuid(), ?, gen_random_uuid(), 'DRAFT', NOW(), "
                                + "'{}'::jsonb)", customer);
            }
        }
    }

    @Test
    void aDesignNobodyCouldOwnAProjectForStopsTheMigration() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            UUID orphan;
            try (Connection db = connect(postgres)) {
                RawSql.update(db, "SET session_replication_role = replica");
                orphan = design(db, customer(db, null), null, "DRAFT", null);
                RawSql.update(db, "SET session_replication_role = origin");
            }
            assertThatThrownBy(() -> flyway(postgres, MIGRATION).migrate()).isInstanceOf(FlywayException.class)
                    .hasMessageContaining(orphan.toString());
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

    private static UUID project(Connection db, UUID customer, UUID owner, String name) throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, "
                + "created_at) VALUES (?, ?, ?, ?, 'ACTIVE', NOW())", id, customer, owner, name);
        return id;
    }

    private static UUID design(Connection db, UUID customer, UUID owner, String status, UUID project)
            throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, "
                + "created_at, archived_at, current_artifacts, project_id) VALUES (?, ?, gen_random_uuid(), ?, ?, "
                + "NOW(), " + ("ARCHIVED".equals(status) ? "NOW()" : "NULL") + ", '{}'::jsonb, ?)", id, customer,
                owner, status, project);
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
