package com.stockflow;

import com.stockflow.support.RawSql;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The design-project tables on a freshly migrated database. Proves the rules they state: a design joins a project of its own customer only, one
 * waiting for review neither leaves its project nor moves (though it may join one), a design waits in one round at a
 * time, and a project's history is append-only.
 */
class DesignProjectsSchemaTest {

    @Test
    void aProjectKeepsItsCustomersDesignsAndAWaitingDesignInPlace() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                    .locations("classpath:db/migration").load().migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                UUID customer = UUID.randomUUID();
                UUID stranger = UUID.randomUUID();
                UUID user = UUID.randomUUID();
                UUID draft = UUID.randomUUID();
                UUID project = UUID.randomUUID();
                UUID other = UUID.randomUUID();
                UUID strangers = UUID.randomUUID();
                RawSql.update(db, "SET session_replication_role = replica");
                for (Object[] row : new Object[][] {{project, customer}, {other, customer}, {strangers, stranger}}) {
                    RawSql.update(db, "INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, "
                            + "created_at) VALUES (?, ?, ?, 'P', 'ACTIVE', NOW())", row[0], row[1], user);
                }
                // Every design is in a project (BR-23.1, V20270203000100): even with the foreign keys off, a design
                // with none is refused.
                RawSql.refusedBy(db, "project_id", "BR-23.1", "INSERT INTO design.design_draft (id, customer_id, "
                        + "product_id, name, status, created_at, current_artifacts) VALUES (?, ?, gen_random_uuid(), "
                        + "'D', 'DRAFT', NOW(), '{}'::jsonb)", UUID.randomUUID(), customer);
                RawSql.update(db, "INSERT INTO design.design_draft (id, customer_id, product_id, name, status, "
                        + "created_at, current_artifacts, review_requested_at, project_id) VALUES (?, ?, "
                        + "gen_random_uuid(), 'D', 'PENDING_REVIEW', NOW(), '{}'::jsonb, NOW(), ?)", draft, customer,
                        project);
                RawSql.update(db, "SET session_replication_role = DEFAULT");

                // Another customer's project does not take the design.
                RawSql.refused(db, "fk_design_draft_project", "UPDATE design.design_draft SET project_id = ? "
                        + "WHERE id = ?", strangers, draft);
                // Waiting for review, it neither leaves its project nor moves.
                RawSql.refused(db, "tg_design_draft_project_while_pending", "UPDATE design.design_draft SET "
                        + "project_id = ? WHERE id = ?", other, draft);
                RawSql.refused(db, "tg_design_draft_project_while_pending", "UPDATE design.design_draft SET "
                        + "project_id = NULL WHERE id = ?", draft);

                // A design waits in one round at a time.
                UUID round = UUID.randomUUID();
                UUID second = UUID.randomUUID();
                RawSql.update(db, "SET session_replication_role = replica");
                for (UUID id : new UUID[] {round, second}) {
                    RawSql.update(db, "INSERT INTO design.design_review_round (id, project_id, submitted_by, "
                            + "submitted_at, created_at, image_rights_terms) VALUES (?, ?, ?, NOW(), NOW(), "
                            + "'IMAGE-RIGHTS/1')", id, project, user);
                }
                // Waiting for the coordinator: Sales forwarded it (V20270411000500); the user is not a real account.
                RawSql.update(db, "INSERT INTO design.design_review_round_design (round_id, draft_id, sales_outcome, "
                        + "sales_decided_at, sales_decided_by) VALUES (?, ?, 'FORWARDED', NOW(), ?)", round, draft, user);
                RawSql.update(db, "SET session_replication_role = DEFAULT");
                RawSql.refused(db, "uk_design_review_round_design_waiting", "INSERT INTO "
                        + "design.design_review_round_design (round_id, draft_id) VALUES (?, ?)", second, draft);

                // The project's history is append-only.
                UUID event = UUID.randomUUID();
                RawSql.update(db, "SET session_replication_role = replica");
                RawSql.update(db, "INSERT INTO design.design_project_event (id, project_id, actor_id, event, notes, "
                        + "created_at) VALUES (?, ?, ?, 'PROJECT_CREATED', 'P', NOW())", event, project, user);
                RawSql.update(db, "SET session_replication_role = DEFAULT");
                assertThat(RawSql.text(db, "SELECT event FROM design.design_project_event WHERE id = ?", event))
                        .isEqualTo("PROJECT_CREATED");
                assertThatThrownBy(() -> RawSql.update(db, "DELETE FROM design.design_project_event WHERE id = ?",
                        event)).hasMessageContaining("append-only");
            }
        }
    }
}
