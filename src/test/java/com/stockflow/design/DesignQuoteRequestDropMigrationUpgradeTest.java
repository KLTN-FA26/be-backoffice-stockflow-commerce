package com.stockflow.design;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270205000100 on the real upgrade path: a single design's quote request is gone (owner decision 2026-12-01, Q1).
 * Before the table is dropped, the chat card of a per-design request still open closes as the application closed
 * one, a card already acted on and a project request's card are left alone, and the publications nothing can read or
 * deliver any more go: the incomplete ones of the two deleted events, and those of the removed
 * {@code DesignReviewed} listener; a waiting {@code DesignReviewed} loses the {@code openQuoteRequestId} it named, in
 * Jackson's exact text, or the registry would never find it to mark it complete. A completed publication and one of
 * another event stay. The rows are written with triggers off, as the other upgrade tests do; that nothing writes to
 * the table afterwards is {@code tools/db/qa/99_design_quote_request_drop.sql}'s, which runs after the migration.
 */
class DesignQuoteRequestDropMigrationUpgradeTest {

    private static final String MIGRATION = "20270205000100";
    private static final String CONTRACTS = "com.stockflow.contracts.";
    /** A listener whose {@code DesignReviewed} method went with the request, and one whose method stays. */
    private static final String NOTICES =
            "com.stockflow.notification.internal.service.DesignQuoteRequestNotificationListener";
    private static final String CARDS = "com.stockflow.chat.internal.service.ChatCardListener";

    @Test
    void theOpenCardsCloseTheDeadPublicationsGoAndTheTableIsDropped() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, newestBefore(postgres)).migrate();
            try (Connection db = connect(postgres)) {
                RawSql.update(db, "SET session_replication_role = replica");
                UUID owner = user(db);
                UUID customer = customer(db, owner);
                UUID project = project(db, customer, owner);
                UUID design = design(db, customer, owner, project);
                UUID request = UUID.randomUUID();
                RawSql.update(db, "INSERT INTO design.design_quote_request (id, draft_id, requested_by, cartons, "
                        + "status, created_at) VALUES (?, ?, ?, 20, 'OPEN', NOW())", request, design, owner);

                UUID conversation = conversation(db, customer);
                String designPayload = "{\"scope\": \"DESIGN\", \"requestId\": \"" + request + "\", \"designId\": \""
                        + design + "\", \"cartons\": 20, \"requestStatus\": \"OPEN\"}";
                UUID openDesignCard = card(db, conversation, 1, designPayload, "OPEN");
                UUID actedDesignCard = card(db, conversation, 2, designPayload, "ACTED");
                String projectPayload = "{\"scope\": \"PROJECT\", \"requestId\": \"" + UUID.randomUUID()
                        + "\", \"projectId\": \"" + project + "\", \"status\": \"OPEN\"}";
                UUID projectCard = card(db, conversation, 3, projectPayload, "OPEN");

                UUID asked = publication(db, NOTICES + ".on(" + CONTRACTS + "DesignQuoteRequested)",
                        "DesignQuoteRequested", "{\"requestId\":\"" + request + "\"}", false);
                UUID closed = publication(db, CARDS + ".on(" + CONTRACTS + "DesignQuoteRequestClosed)",
                        "DesignQuoteRequestClosed", "{\"requestId\":\"" + request + "\"}", false);
                UUID delivered = publication(db, NOTICES + ".on(" + CONTRACTS + "DesignQuoteRequested)",
                        "DesignQuoteRequested", "{\"requestId\":\"" + UUID.randomUUID() + "\"}", true);
                UUID unrelated = publication(db, NOTICES + ".on(" + CONTRACTS + "DesignProjectQuoteRequested)",
                        "DesignProjectQuoteRequested", "{\"requestId\":\"" + UUID.randomUUID() + "\"}", false);
                String reviewed = "{\"designId\":\"" + design + "\",\"ownerUserId\":\"" + owner
                        + "\",\"outcome\":\"APPROVED\",\"sku\":\"KH-LY-01\",\"decidedAt\":\"2027-02-04T03:00:00Z\"";
                UUID reviewedToCards = publication(db, CARDS + ".on(" + CONTRACTS + "DesignReviewed)",
                        "DesignReviewed", reviewed + ",\"openQuoteRequestId\":\"" + request + "\"}", false);
                UUID reviewedToRemovedListener = publication(db, NOTICES + ".on(" + CONTRACTS + "DesignReviewed)",
                        "DesignReviewed", reviewed + ",\"openQuoteRequestId\":\"" + request + "\"}", false);
                RawSql.update(db, "SET session_replication_role = origin");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.text(db, "SELECT to_regclass('design.design_quote_request')::text"))
                        .as("the table is gone").isNull();

                assertThat(RawSql.text(db, "SELECT card_state || ' ' || (card_payload ->> 'requestStatus') || ' ' "
                        + "|| (card_payload ->> 'designId') || ' ' || (card_updated_at IS NOT NULL) "
                        + "FROM chat.message WHERE id = ?", openDesignCard))
                        .as("the open card of a design's request closes, as the application closed one")
                        .isEqualTo("CLOSED CLOSED " + design + " true");
                assertThat(RawSql.text(db, "SELECT card_state || ' ' || (card_payload ->> 'requestStatus') "
                        + "FROM chat.message WHERE id = ?", actedDesignCard))
                        .as("a card acted on keeps what it says").isEqualTo("ACTED OPEN");
                assertThat(RawSql.text(db, "SELECT card_state || ' ' || (card_payload = ?::jsonb) || ' ' "
                        + "|| (card_updated_at IS NULL) FROM chat.message WHERE id = ?", projectPayload, projectCard))
                        .as("a project request's card is not touched").isEqualTo("OPEN true true");

                assertThat(RawSql.texts(db, "SELECT id::text FROM event_publication ORDER BY id::text"))
                        .as("what nothing can read or deliver goes; a completed one and another event's stay")
                        .containsExactlyInAnyOrder(delivered.toString(), unrelated.toString(),
                                reviewedToCards.toString())
                        .doesNotContain(asked.toString(), closed.toString(), reviewedToRemovedListener.toString());
                assertThat(RawSql.text(db, "SELECT serialized_event FROM event_publication WHERE id = ?",
                        reviewedToCards)).as("the waiting DesignReviewed reads as the new record writes it")
                        .isEqualTo(reviewed + "}");
            }
        }
    }

    /** The newest migration before this one, whatever merged in between. */
    private static String newestBefore(PostgreSQLContainer<?> postgres) {
        MigrationVersion ours = MigrationVersion.fromVersion(MIGRATION);
        return Arrays.stream(flyway(postgres, MIGRATION).info().all())
                .map(MigrationInfo::getVersion)
                .filter(Objects::nonNull)
                .filter(version -> version.compareTo(ours) < 0)
                .max(Comparator.naturalOrder())
                .orElseThrow()
                .getVersion();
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
                + "is_default, created_at) VALUES (?, ?, ?, 'Thiết kế của tôi', 'ACTIVE', TRUE, NOW())", id, customer,
                owner);
        return id;
    }

    private static UUID design(Connection db, UUID customer, UUID owner, UUID project) throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, "
                + "created_at, current_artifacts, project_id) VALUES (?, ?, gen_random_uuid(), ?, 'APPROVED', NOW(), "
                + "'{}'::jsonb, ?)", id, customer, owner, project);
        return id;
    }

    /** A conversation of the customer, as {@code support/ChatRows} opens one. */
    private static UUID conversation(Connection db, UUID customer) throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO chat.conversation (id, customer_id, subject, status, opened_by_type, "
                + "status_changed_at, last_message_seq, last_message_at, version, created_at) VALUES (?, ?, 'Báo giá', "
                + "'QUEUED', 'CUSTOMER', NOW(), 3, NOW(), 0, NOW())", id, customer);
        return id;
    }

    /** A quote request card, as {@code ChatMessage.card} posts one: the system's, for the customer to see. */
    private static UUID card(Connection db, UUID conversation, int seq, String payload, String state)
            throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO chat.message (id, conversation_id, seq, sender_type, body, sent_at, version, "
                + "created_at, kind, visibility, card_kind, card_payload, card_state) VALUES (?, ?, ?, 'SYSTEM', "
                + "'Yêu cầu báo giá', NOW(), 0, NOW(), 'CARD', 'CUSTOMER', 'QUOTE_REQUEST', ?::jsonb, ?)", id,
                conversation, seq, payload, state);
        return id;
    }

    private static UUID publication(Connection db, String listener, String event, String text, boolean completed)
            throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO event_publication (id, listener_id, event_type, serialized_event, "
                + "publication_date, completion_date) VALUES (?, ?, ?, ?, NOW(), "
                + (completed ? "NOW()" : "NULL") + ")", id, listener, CONTRACTS + event, text);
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
