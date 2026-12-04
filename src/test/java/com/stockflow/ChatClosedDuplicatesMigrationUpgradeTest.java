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
 * Audit round 2 C6 and the demo sample card: {@code chat_merge_same_project} over the general conversations
 * V20270301000800 closed as duplicates - their read markers move to their last message and their open cards are posted
 * again into the customer's open general conversation, the old copy SUPERSEDED naming where it went, as a merge does -
 * and {@code demo_chat_sample_card_skus} over the demo's sample card written with its SKUs as codes.
 */
class ChatClosedDuplicatesMigrationUpgradeTest {

    private static final String BEFORE_PROJECTS = "20270301000700";
    private static final String MIGRATION = versionOf("db/migration", "chat_merge_same_project");
    private static final String DEMO_MIGRATION = versionOf("db/demo", "demo_chat_sample_card_skus");
    private static final UUID CUSTOMER = UUID.fromString("0193a000-0000-7000-8000-00000000c601");
    private static final UUID AGENT = UUID.fromString("0193a000-0000-7000-8000-00000000a601");
    private static final UUID PROJECT = UUID.fromString("0193a000-0000-7000-8000-00000000d601");
    private static final UUID KEPT = UUID.fromString("0193a000-0000-7000-8000-000000000601");
    private static final UUID DUPLICATE = UUID.fromString("0193a000-0000-7000-8000-000000000602");
    private static final UUID CONTEXT = UUID.fromString("0193a000-0000-7000-8000-000000000603");
    private static final UUID OPEN_CARD = UUID.fromString("0193a000-0000-7000-8000-000000000604");
    private static final UUID ACTED_CARD = UUID.fromString("0193a000-0000-7000-8000-000000000605");
    private static final UUID FIRST_TEXT = UUID.fromString("0193a000-0000-7000-8000-000000000606");

    private static String versionOf(String location, String description) {
        try {
            var found = new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
                    .getResources("classpath:" + location + "/V*__" + description + ".sql");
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
    void theClosedDuplicatesHandOnTheirOpenCardsAndStopCounting() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE_PROJECTS, false).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                RawSql.update(db, "INSERT INTO identity.app_user (id, username, email, password_hash, status, version, "
                        + "created_at) VALUES (?, 'c6qa', 'c6qa@example.com', '!x', 'ACTIVE', 0, NOW())", AGENT);
                RawSql.update(db, "INSERT INTO customer.customer (id, email, full_name, status, created_at) VALUES (?, "
                        + "'c6@khachhang.example', 'Upgrade customer', 'ACTIVE', NOW())", CUSTOMER);
                RawSql.update(db, "INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, "
                        + "created_at) VALUES (?, ?, ?, 'Du an C6', 'ACTIVE', NOW())", PROJECT, CUSTOMER, AGENT);
                conversation(db, KEPT, "NOW() - INTERVAL '1 hour'");
                conversation(db, DUPLICATE, "NOW() - INTERVAL '2 days'");
                text(db, UUID.randomUUID(), KEPT, 1);
                text(db, FIRST_TEXT, DUPLICATE, 1);
                RawSql.update(db, "INSERT INTO chat.conversation_context (id, conversation_id, kind, design_project_id, "
                        + "is_primary, attached_at, version, created_at) VALUES (?, ?, 'DESIGN_PROJECT', ?, TRUE, NOW(),"
                        + " 0, NOW())", CONTEXT, DUPLICATE, PROJECT);
                card(db, OPEN_CARD, DUPLICATE, 2, "OPEN", CONTEXT);
                card(db, ACTED_CARD, DUPLICATE, 3, "ACTED", null);
                RawSql.update(db, "UPDATE chat.conversation SET last_message_seq = CASE id WHEN ? THEN 1 ELSE 3 END "
                        + "WHERE id IN (?, ?)", KEPT, KEPT, DUPLICATE);
                RawSql.update(db, "INSERT INTO chat.participant_read (id, conversation_id, user_id, reader_type, "
                        + "last_read_seq, last_read_message_id, last_read_at, version, created_at) VALUES "
                        + "(gen_random_uuid(), ?, ?, 'STAFF', 1, ?, NOW(), 0, NOW())", DUPLICATE, AGENT, FIRST_TEXT);

                flyway(postgres, "20270301000800", false).migrate();
                assertThat(status(db, DUPLICATE)).as("V20270301000800 closed it").isEqualTo("CLOSED");
                flyway(postgres, MIGRATION, false).migrate();

                assertThat(RawSql.number(db, "SELECT last_read_seq FROM chat.participant_read WHERE conversation_id = "
                        + "? AND user_id = ?", DUPLICATE, AGENT)).as("the marker counts nothing any more").isEqualTo(3);
                assertThat(RawSql.text(db, "SELECT card_state FROM chat.message WHERE id = ?", OPEN_CARD))
                        .isEqualTo("SUPERSEDED");
                String movedTo = RawSql.text(db, "SELECT card_payload ->> 'movedTo' FROM chat.message WHERE id = ?",
                        OPEN_CARD);
                assertThat(RawSql.text(db, "SELECT card_payload ->> 'movedToConversation' FROM chat.message WHERE "
                        + "id = ?", OPEN_CARD)).isEqualTo(KEPT.toString());
                assertThat(RawSql.text(db, "SELECT conversation_id || '/' || seq || '/' || card_state || '/' || "
                        + "card_kind || '/' || (card_payload ->> 'transferContent') FROM chat.message WHERE id = "
                        + "?::uuid", movedTo)).isEqualTo(KEPT + "/2/OPEN/PAYMENT_INFO/C6 DOT1");
                assertThat(RawSql.text(db, "SELECT c.design_project_id::text FROM chat.message m JOIN "
                        + "chat.conversation_context c ON c.id = m.context_id AND c.conversation_id = m.conversation_id "
                        + "WHERE m.id = ?::uuid", movedTo)).as("its document attached where it went")
                        .isEqualTo(PROJECT.toString());
                assertThat(RawSql.number(db, "SELECT last_message_seq FROM chat.conversation WHERE id = ?", KEPT))
                        .isEqualTo(2);
                assertThat(RawSql.text(db, "SELECT card_state FROM chat.message WHERE id = ?", ACTED_CARD))
                        .as("a card already acted on stays").isEqualTo("ACTED");
                assertThat(RawSql.number(db, "SELECT count(*) FROM chat.conversation_event WHERE conversation_id = ? "
                        + "AND type = 'CARD_SENT'", KEPT)).isEqualTo(1);
            }
        }
    }

    @Test
    void theDemoSampleCardNamesItsSkusAsObjects() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, DEMO_MIGRATION, true).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                String card = "c4a70000-0000-4000-8000-000000000209";
                assertThat(RawSql.text(db, "SELECT jsonb_typeof(card_payload -> 'skus' -> 0) FROM chat.message "
                        + "WHERE id = ?::uuid", card)).isEqualTo("object");
                assertThat(RawSql.text(db, "SELECT (card_payload -> 'skus' -> 0 ->> 'sku') || '/' || "
                        + "jsonb_array_length(card_payload -> 'skus' -> 0 -> 'media') || '/' || "
                        + "coalesce(card_payload -> 'skus' -> 0 ->> 'answer', '-') FROM chat.message WHERE id = ?::uuid",
                        card)).isEqualTo("KH-DEMO-CUP-01/1/-");
                assertThat(RawSql.number(db, "SELECT count(*) FROM chat.message WHERE card_kind = 'SAMPLE_APPROVAL' "
                        + "AND EXISTS (SELECT 1 FROM jsonb_array_elements(card_payload -> 'skus') e "
                        + "WHERE jsonb_typeof(e) = 'string')")).as("no card left in the old shape").isZero();
            }
        }
    }

    private static String status(Connection db, UUID id) throws SQLException {
        return RawSql.text(db, "SELECT status FROM chat.conversation WHERE id = ?", id);
    }

    private static void conversation(Connection db, UUID id, String lastMessageAt) throws SQLException {
        RawSql.update(db, "INSERT INTO chat.conversation (id, customer_id, status, opened_by_type, status_changed_at, "
                + "assigned_agent_id, assigned_at, version, created_at) VALUES (?, ?, 'ASSIGNED', 'CUSTOMER', NOW(), "
                + "?, NOW(), 0, NOW() - INTERVAL '3 days')", id, CUSTOMER, AGENT);
        RawSql.update(db, "UPDATE chat.conversation SET status = 'ACTIVE', last_message_seq = 1, last_message_at = "
                + lastMessageAt + " WHERE id = ?", id);
    }

    private static void text(Connection db, UUID id, UUID conversation, int seq) throws SQLException {
        RawSql.update(db, "INSERT INTO chat.message (id, conversation_id, seq, sender_type, sender_id, kind, visibility,"
                + " body, sent_at, version, created_at) VALUES (?, ?, ?, 'AGENT', ?, 'TEXT', 'CUSTOMER', 'Chao anh', "
                + "NOW() - INTERVAL '2 days', 0, NOW())", id, conversation, seq, AGENT);
    }

    private static void card(Connection db, UUID id, UUID conversation, int seq, String state, UUID context)
            throws SQLException {
        RawSql.update(db, "INSERT INTO chat.message (id, conversation_id, seq, sender_type, kind, visibility, body, "
                + "sent_at, context_id, card_kind, card_payload, card_state, version, created_at) VALUES (?, ?, ?, "
                + "'SYSTEM', 'CARD', 'CUSTOMER', 'Thong tin chuyen khoan', NOW() - INTERVAL '2 days', ?, "
                + "'PAYMENT_INFO', '{\"transferContent\":\"C6 DOT1\"}'::jsonb, ?, 0, NOW())", id, conversation, seq,
                context, state);
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target, boolean demo) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations(demo ? new String[] {"classpath:db/migration", "classpath:db/demo"}
                        : new String[] {"classpath:db/migration"})
                .target(target)
                .load();
    }
}
