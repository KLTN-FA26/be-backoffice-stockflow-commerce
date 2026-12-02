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
 * V20270210000100 over conversations written before it (CHAT-HOP-DONG §2.6): {@code general} is read off when the
 * contexts were attached (a card's later context leaves a general conversation general), {@code awaiting_reply_since}
 * is the first customer message after the last customer-visible staff message, and a conversation left in the
 * flag-only WAITING_ON_INTERNAL goes back to ACTIVE with a system log line - the database then requires an open
 * internal question for that status (V20270210000200).
 */
class ChatOverhaulMigrationUpgradeTest {

    private static final String BEFORE = "20270206000100";
    private static final String MIGRATION = "20270210000100";
    private static final UUID CUSTOMER = UUID.fromString("0193a000-0000-7000-8000-00000000c001");
    private static final UUID AGENT = UUID.fromString("0193a000-0000-7000-8000-00000000a001");
    private static final UUID ORDER = UUID.fromString("0193a000-0000-7000-8000-00000000d001");
    private static final UUID GENERAL = UUID.fromString("0193a000-0000-7000-8000-000000000001");
    private static final UUID ABOUT_ORDER = UUID.fromString("0193a000-0000-7000-8000-000000000002");
    private static final UUID UNANSWERED = UUID.fromString("0193a000-0000-7000-8000-000000000003");
    private static final UUID ANSWERED = UUID.fromString("0193a000-0000-7000-8000-000000000004");
    private static final UUID WAITING = UUID.fromString("0193a000-0000-7000-8000-000000000005");

    @Test
    void conversationsWrittenBeforeAreReadAgain() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                RawSql.update(db, "INSERT INTO identity.app_user (id, username, email, password_hash, status, version, "
                        + "created_at) VALUES (?, 'qa', 'qa@example.com', '!x', 'ACTIVE', 0, NOW())", AGENT);
                RawSql.update(db, "INSERT INTO customer.customer (id, email, full_name, status, created_at) VALUES "
                        + "(?, 'upg@khachhang.example', 'Upgrade customer', 'ACTIVE', NOW())", CUSTOMER);
                RawSql.update(db, "INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, "
                        + "status, total_amount, currency, placed_at, version, created_at, hold_reason) VALUES (?, "
                        + "'SO-20991231-000001', ?, gen_random_uuid(), 'ON_HOLD', 1000, 'VND', NOW(), 0, NOW(), "
                        + "'CREDIT')", ORDER, CUSTOMER);
                for (UUID id : new UUID[] {GENERAL, ABOUT_ORDER, UNANSWERED, ANSWERED, WAITING}) {
                    conversation(db, id);
                }
                // General: opened about nothing, an order attached a day later (a card).
                context(db, GENERAL, "NOW() - INTERVAL '1 day'");
                // About the order from the start: attached as it opened.
                context(db, ABOUT_ORDER, "(SELECT created_at FROM chat.conversation WHERE id = '" + ABOUT_ORDER + "')");
                message(db, UNANSWERED, 1, "AGENT", "CUSTOMER", "NOW() - INTERVAL '30 minutes'");
                message(db, UNANSWERED, 2, "CUSTOMER", "CUSTOMER", "NOW() - INTERVAL '20 minutes'");
                message(db, UNANSWERED, 3, "CUSTOMER", "CUSTOMER", "NOW() - INTERVAL '10 minutes'");
                message(db, ANSWERED, 1, "CUSTOMER", "CUSTOMER", "NOW() - INTERVAL '20 minutes'");
                message(db, ANSWERED, 2, "AGENT", "CUSTOMER", "NOW() - INTERVAL '10 minutes'");
                RawSql.update(db, "UPDATE chat.conversation SET status = 'WAITING_ON_INTERNAL' WHERE id = ?", WAITING);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.text(db, "SELECT general::text FROM chat.conversation WHERE id = ?", GENERAL))
                        .as("a card's later context leaves it general").isEqualTo("true");
                assertThat(RawSql.text(db, "SELECT general::text FROM chat.conversation WHERE id = ?", ABOUT_ORDER))
                        .isEqualTo("false");
                assertThat(RawSql.number(db, "SELECT count(*) FROM chat.conversation WHERE id = ? AND "
                        + "awaiting_reply_since = (SELECT sent_at FROM chat.message WHERE conversation_id = ? AND "
                        + "seq = 2)", UNANSWERED, UNANSWERED)).as("the first unanswered customer message").isOne();
                assertThat(RawSql.number(db, "SELECT count(*) FROM chat.conversation WHERE id = ? AND "
                        + "awaiting_reply_since IS NULL", ANSWERED)).isOne();
                assertThat(RawSql.text(db, "SELECT status FROM chat.conversation WHERE id = ?", WAITING))
                        .isEqualTo("ACTIVE");
                assertThat(RawSql.number(db, "SELECT count(*) FROM chat.conversation_event WHERE conversation_id = ? "
                        + "AND type = 'STATUS_CHANGED' AND actor_type = 'SYSTEM' AND from_status = "
                        + "'WAITING_ON_INTERNAL' AND to_status = 'ACTIVE'", WAITING)).isOne();
            }
        }
    }

    private static void conversation(Connection db, UUID id) throws SQLException {
        RawSql.update(db, "INSERT INTO chat.conversation (id, customer_id, status, opened_by_type, status_changed_at, "
                + "assigned_agent_id, assigned_at, version, created_at) VALUES (?, ?, 'ASSIGNED', 'CUSTOMER', NOW(), "
                + "?, NOW(), 0, NOW() - INTERVAL '3 days')", id, CUSTOMER, AGENT);
        RawSql.update(db, "UPDATE chat.conversation SET status = 'ACTIVE' WHERE id = ?", id);
    }

    private static void context(Connection db, UUID conversation, String attachedAt) throws SQLException {
        RawSql.update(db, "INSERT INTO chat.conversation_context (id, conversation_id, kind, order_id, is_primary, "
                + "attached_at, version, created_at) VALUES (gen_random_uuid(), ?, 'ORDER', ?, TRUE, " + attachedAt
                + ", 0, NOW())", conversation, ORDER);
    }

    private static void message(Connection db, UUID conversation, int seq, String sender, String visibility,
                                String sentAt) throws SQLException {
        RawSql.update(db, "INSERT INTO chat.message (id, conversation_id, seq, kind, visibility, sender_type, "
                + "sender_id, body, sent_at, version, created_at) VALUES (gen_random_uuid(), ?, ?, 'TEXT', ?, ?, ?, "
                + "'Xin chao', " + sentAt + ", 0, NOW())", conversation, seq, visibility, sender, AGENT);
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
