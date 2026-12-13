package com.stockflow.design;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.stockflow.support.RawSql;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * V20270411000500 over rows written before it (task 2.14, 3.6): a round row the coordinator decided, or of a design
 * waiting for the coordinator, comes out forwarded by Sales - by the customer's salesperson, else by an active Sales
 * Manager, never by the customer who submitted it - a row of a design still waiting for Sales stays unhandled, and
 * every round gets the first wording of the image-rights commitment. A row with no Sales account to name, or a design
 * waiting for the coordinator without an open row, stops the migration (QD-1). That a new row cannot break the rules
 * is {@code tools/db/qa/99_design_print_choice.sql}'s.
 */
class DesignSalesReviewMigrationUpgradeTest {

    private static final String BEFORE = "20270411000400";
    private static final String SALES_REQUIRED = "20270411000500";

    @Test
    void roundRowsBeforeTheSalesStepAreForwardedAndEveryRoundCarriesTheCommitment() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            UUID owned;
            UUID unowned;
            UUID waitingForSales;
            UUID sale;
            UUID manager;
            UUID submitter;
            try (Connection db = connect(postgres)) {
                RawSql.update(db, "SET session_replication_role = replica");
                sale = user(db);
                manager = salesManager(db);
                submitter = user(db);
                UUID ownedCustomer = customer(db, sale);
                UUID unownedCustomer = customer(db, null);
                UUID ownedProject = project(db, ownedCustomer, submitter);
                UUID unownedProject = project(db, unownedCustomer, submitter);
                UUID ownedRound = round(db, ownedProject, submitter);
                UUID unownedRound = round(db, unownedProject, submitter);
                // Waiting for the coordinator, of a customer with a salesperson; approved, of one without; and one
                // still waiting for Sales.
                owned = design(db, ownedCustomer, submitter, ownedProject, "PENDING_REVIEW");
                RawSql.update(db, "INSERT INTO design.design_review_round_design (round_id, draft_id) VALUES (?, ?)",
                        ownedRound, owned);
                unowned = design(db, unownedCustomer, submitter, unownedProject, "APPROVED");
                RawSql.update(db, "INSERT INTO design.design_review_round_design (round_id, draft_id, outcome, "
                        + "decided_at) VALUES (?, ?, 'APPROVED', NOW())", unownedRound, unowned);
                waitingForSales = design(db, ownedCustomer, submitter, ownedProject, "SALES_REVIEW");
                RawSql.update(db, "INSERT INTO design.design_review_round_design (round_id, draft_id) VALUES (?, ?)",
                        unownedRound, waitingForSales);
                RawSql.update(db, "SET session_replication_role = origin");
            }

            flyway(postgres, SALES_REQUIRED).migrate();

            try (Connection db = connect(postgres)) {
                assertThat(RawSql.number(db, "SELECT count(*) FROM design.design_review_round_design WHERE draft_id = "
                        + "?::uuid AND sales_outcome = 'FORWARDED' AND sales_decided_by = ?::uuid", owned, sale))
                        .as("forwarded by the customer's salesperson").isEqualTo(1);
                assertThat(RawSql.number(db, "SELECT count(*) FROM design.design_review_round_design WHERE draft_id = "
                        + "?::uuid AND sales_outcome = 'FORWARDED' AND sales_decided_by = ?::uuid", unowned, manager))
                        .as("no salesperson: by the active Sales Manager").isEqualTo(1);
                assertThat(RawSql.number(db, "SELECT count(*) FROM design.design_review_round_design WHERE draft_id = "
                        + "?::uuid AND sales_outcome IS NULL", waitingForSales))
                        .as("still waiting for Sales").isEqualTo(1);
                assertThat(RawSql.number(db, "SELECT count(*) FROM design.design_review_round "
                        + "WHERE image_rights_terms IS DISTINCT FROM 'IMAGE-RIGHTS/1'")).isZero();
                RawSql.refused(db, "ck_design_review_round_design_order", "UPDATE design.design_review_round_design "
                        + "SET outcome = 'APPROVED', decided_at = NOW() WHERE draft_id = ?::uuid", waitingForSales);
            }
        }
    }

    @Test
    void aRowWithNoSalesAccountToNameStopsTheMigrationRatherThanNamingTheCustomer() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = connect(postgres)) {
                RawSql.update(db, "SET session_replication_role = replica");
                UUID submitter = user(db);
                UUID customer = customer(db, null);
                UUID project = project(db, customer, submitter);
                UUID approved = design(db, customer, submitter, project, "APPROVED");
                RawSql.update(db, "INSERT INTO design.design_review_round_design (round_id, draft_id, outcome, "
                        + "decided_at) VALUES (?, ?, 'APPROVED', NOW())", round(db, project, submitter), approved);
                RawSql.update(db, "SET session_replication_role = origin");
            }
            assertThatThrownBy(() -> flyway(postgres, SALES_REQUIRED).migrate())
                    .hasMessageContaining("no salesperson nor active Sales Manager")
                    .hasMessageContaining("rebuild the database (QD-1)");
        }
    }

    @Test
    void aDesignWaitingForTheCoordinatorWithoutAnOpenRowStopsTheMigration() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = connect(postgres)) {
                RawSql.update(db, "SET session_replication_role = replica");
                UUID submitter = user(db);
                UUID customer = customer(db, user(db));
                design(db, customer, submitter, project(db, customer, submitter), "PENDING_REVIEW");
                RawSql.update(db, "SET session_replication_role = origin");
            }
            assertThatThrownBy(() -> flyway(postgres, SALES_REQUIRED).migrate())
                    .hasMessageContaining("without an open review round row")
                    .hasMessageContaining("rebuild the database (QD-1)");
        }
    }

    /** An active user holding the Sales Manager role (the baseline seeds the role, not a holder). */
    private static UUID salesManager(Connection db) throws SQLException {
        UUID id = user(db);
        RawSql.update(db, "INSERT INTO identity.user_role (id, user_id, role_id, created_at) SELECT gen_random_uuid(), "
                + "?, r.id, NOW() FROM identity.app_role r WHERE r.code = 'SALES_MANAGER'", id);
        return id;
    }

    private static UUID user(Connection db) throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO identity.app_user (id, username, email, password_hash, status, created_at) "
                + "VALUES (?, ?, ?, '!x', 'ACTIVE', NOW())", id, "upg-" + id, "upg-" + id + "@example.com");
        return id;
    }

    private static UUID customer(Connection db, UUID owner) throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO customer.customer (id, full_name, email, status, created_at, "
                + "sales_owner_id, sales_owner_since, sales_owner_state) VALUES (?, 'Upgrade', ?, 'ACTIVE', NOW(), "
                + "?, " + (owner == null ? "NULL, 'UNASSIGNED'" : "NOW(), 'ASSIGNED'") + ")", id,
                "upg-" + id + "@example.com", owner);
        return id;
    }

    private static UUID project(Connection db, UUID customer, UUID owner) throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, "
                + "created_at) VALUES (?, ?, ?, 'Bộ nhận diện', 'ACTIVE', NOW())", id, customer, owner);
        return id;
    }

    private static UUID round(Connection db, UUID project, UUID by) throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO design.design_review_round (id, project_id, submitted_by, submitted_at, "
                + "created_at) VALUES (?, ?, ?, NOW(), NOW())", id, project, by);
        return id;
    }

    /** A design of the form before the studio (no template), which the print columns' checks leave alone. */
    private static UUID design(Connection db, UUID customer, UUID owner, UUID project, String status)
            throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, "
                + "created_at, current_artifacts, project_id) VALUES (?, ?, gen_random_uuid(), ?, ?, NOW(), "
                + "'{}'::jsonb, ?)", id, customer, owner, status, project);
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
