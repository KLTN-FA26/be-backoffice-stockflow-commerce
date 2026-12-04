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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V20270301000800 over conversations written before it (owner decision Q8: one conversation per design project plus
 * one general one per customer): every existing conversation becomes general, a customer with several open ones keeps
 * the most recently active and the others are CLOSED with a system log line and their open internal questions
 * withdrawn, ended conversations are left alone - and afterwards the database refuses a second open general one.
 */
class ChatConversationProjectMigrationUpgradeTest {

    private static final String BEFORE = "20270301000700";
    private static final String MIGRATION = "20270301000800";
    private static final UUID CUSTOMER = UUID.fromString("0193a000-0000-7000-8000-00000000c001");
    private static final UUID OTHER = UUID.fromString("0193a000-0000-7000-8000-00000000c002");
    private static final UUID AGENT = UUID.fromString("0193a000-0000-7000-8000-00000000a001");
    private static final UUID EXPERT = UUID.fromString("0193a000-0000-7000-8000-00000000a002");
    private static final UUID NEWEST = UUID.fromString("0193a000-0000-7000-8000-000000000001");
    private static final UUID OLDER = UUID.fromString("0193a000-0000-7000-8000-000000000002");
    private static final UUID ABOUT_ORDER = UUID.fromString("0193a000-0000-7000-8000-000000000003");
    private static final UUID RESOLVED = UUID.fromString("0193a000-0000-7000-8000-000000000004");
    private static final UUID OTHERS_ONLY = UUID.fromString("0193a000-0000-7000-8000-000000000005");

    @Test
    void oneOpenGeneralConversationPerCustomerIsKept() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                user(db, AGENT, "qa");
                user(db, EXPERT, "qa2");
                customer(db, CUSTOMER, "upg@khachhang.example");
                customer(db, OTHER, "upg2@khachhang.example");
                conversation(db, NEWEST, CUSTOMER, "NOW() - INTERVAL '1 hour'");
                conversation(db, OLDER, CUSTOMER, "NOW() - INTERVAL '2 days'");
                conversation(db, ABOUT_ORDER, CUSTOMER, "NOW() - INTERVAL '1 day'");
                RawSql.update(db, "UPDATE chat.conversation SET general = FALSE WHERE id = ?", ABOUT_ORDER);
                conversation(db, RESOLVED, CUSTOMER, "NOW()");
                RawSql.update(db, "UPDATE chat.conversation SET status = 'RESOLVED', resolved_at = NOW(), reopen_until = NOW() + INTERVAL '7 days' WHERE id = ?",
                        RESOLVED);
                conversation(db, OTHERS_ONLY, OTHER, "NOW() - INTERVAL '5 days'");
                RawSql.update(db, "INSERT INTO chat.internal_request (id, conversation_id, asked_by, assignee_id, "
                        + "question, status, asked_at, version, created_at) VALUES (gen_random_uuid(), ?, ?, ?, "
                        + "'Con hang khong?', 'OPEN', NOW(), 0, NOW())", OLDER, AGENT, EXPERT);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.number(db, "SELECT count(*) FROM chat.conversation WHERE general AND project_id IS "
                        + "NULL")).as("every conversation so far is general").isEqualTo(5);
                assertThat(status(db, NEWEST)).as("the most recently active stays open").isEqualTo("ACTIVE");
                assertThat(status(db, OLDER)).isEqualTo("CLOSED");
                assertThat(status(db, ABOUT_ORDER)).isEqualTo("CLOSED");
                assertThat(status(db, RESOLVED)).as("an ended one is left alone").isEqualTo("RESOLVED");
                assertThat(status(db, OTHERS_ONLY)).as("another customer's only one").isEqualTo("ACTIVE");
                assertThat(RawSql.number(db, "SELECT count(*) FROM chat.conversation_event WHERE type = "
                        + "'STATUS_CHANGED' AND actor_type = 'SYSTEM' AND to_status = 'CLOSED' AND conversation_id "
                        + "IN (?, ?)", OLDER, ABOUT_ORDER)).isEqualTo(2);
                assertThat(RawSql.text(db, "SELECT status || ':' || withdrawn_reason FROM chat.internal_request WHERE "
                        + "conversation_id = ?", OLDER)).isEqualTo("WITHDRAWN:CONVERSATION_ENDED");

                assertThatThrownBy(() -> conversation(db, UUID.randomUUID(), CUSTOMER, "NOW()"))
                        .as("uk_conversation_open_general").isInstanceOf(SQLException.class)
                        .hasMessageContaining("uk_conversation_open_general");
            }
        }
    }

    private static String status(Connection db, UUID id) throws SQLException {
        return RawSql.text(db, "SELECT status FROM chat.conversation WHERE id = ?", id);
    }

    private static void user(Connection db, UUID id, String name) throws SQLException {
        RawSql.update(db, "INSERT INTO identity.app_user (id, username, email, password_hash, status, version, "
                + "created_at) VALUES (?, ?, ?, '!x', 'ACTIVE', 0, NOW())", id, name, name + "@example.com");
    }

    private static void customer(Connection db, UUID id, String email) throws SQLException {
        RawSql.update(db, "INSERT INTO customer.customer (id, email, full_name, status, created_at) VALUES (?, ?, "
                + "'Upgrade customer', 'ACTIVE', NOW())", id, email);
    }

    private static void conversation(Connection db, UUID id, UUID customer, String lastMessageAt)
            throws SQLException {
        RawSql.update(db, "INSERT INTO chat.conversation (id, customer_id, status, opened_by_type, status_changed_at, "
                + "assigned_agent_id, assigned_at, version, created_at) VALUES (?, ?, 'ASSIGNED', 'CUSTOMER', NOW(), "
                + "?, NOW(), 0, NOW() - INTERVAL '3 days')", id, customer, AGENT);
        RawSql.update(db, "UPDATE chat.conversation SET status = 'ACTIVE', last_message_seq = 1, last_message_at = " + lastMessageAt
                + " WHERE id = ?", id);
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
