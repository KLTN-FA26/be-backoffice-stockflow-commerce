package com.stockflow.support;

import com.stockflow.common.id.Identifiers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.UUID;

/**
 * A chat message as the chat module leaves it (a conversation of the customer, a message in it), written as rows the
 * way {@link ReferenceRows} writes another module's: what a test of something that cites a message needs - the
 * customer's consent to a moved delivery window (kltn-docs 17 BR-28, team plan 4B-8) - without running the chat.
 *
 * <p>Since the chat foundation (V20261124000200) a message names the account that sent it and its place in the
 * conversation, and a conversation is born in one of the states of kltn-docs 16 §5: the conversation here waits in the
 * queue, and the sender is a new account of its own.</p>
 */
public final class ChatRows {

    private ChatRows() {
    }

    /**
     * A message {@code senderType} ({@code CUSTOMER}, {@code AGENT}, {@code SYSTEM}) sent in a new conversation of
     * {@code customerId}, about {@code orderId} or about no order when it is null - or, when the customer has an open
     * general conversation already (one per customer since V20270301000800), the next message of that one. Returns the
     * message.
     */
    public static UUID message(JdbcTemplate jdbc, TransactionTemplate tx, UUID customerId, UUID orderId,
                               String senderType) {
        return message(jdbc, tx, customerId, orderId, senderType, "Dong y doi lich giao", Instant.now());
    }

    /** As {@link #message(JdbcTemplate, TransactionTemplate, UUID, UUID, String)}, saying {@code body} at {@code sentAt}. */
    public static UUID message(JdbcTemplate jdbc, TransactionTemplate tx, UUID customerId, UUID orderId,
                               String senderType, String body, Instant sentAt) {
        UUID conversation = Identifiers.newId();
        UUID message = Identifiers.newId();
        UUID sender = "SYSTEM".equals(senderType) ? null : Identifiers.newId();
        tx.executeWithoutResult(s -> {
            if (sender != null) {
                jdbc.update("""
                        INSERT INTO identity.app_user (id, username, email, password_hash, status, version, created_at)
                        VALUES (?, ?, ?, '!test-no-login', 'ACTIVE', 0, NOW())""", sender, "chat-" + sender,
                        "chat-" + sender + "@example.com");
            }
            // V20270301000800: a customer has one open general conversation - a second message joins it.
            java.util.List<java.util.Map<String, Object>> open = jdbc.queryForList("""
                    SELECT id, COALESCE(last_message_seq, 0) AS seq FROM chat.conversation
                     WHERE customer_id = ? AND project_id IS NULL
                       AND status NOT IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED') FOR UPDATE""", customerId);
            UUID into = open.isEmpty() ? conversation : (UUID) open.getFirst().get("id");
            long seq = open.isEmpty() ? 1 : ((Number) open.getFirst().get("seq")).longValue() + 1;
            if (open.isEmpty()) {
                jdbc.update("""
                        INSERT INTO chat.conversation (id, customer_id, order_id, subject, status, opened_by_type,
                                                       status_changed_at, version, created_at)
                        VALUES (?, ?, ?, 'Lich giao', 'QUEUED', 'CUSTOMER', NOW(), 0, NOW())""",
                        conversation, customerId, orderId);
            }
            jdbc.update("""
                    INSERT INTO chat.message (id, conversation_id, seq, sender_type, sender_id, body, sent_at, version,
                                              created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 0, NOW())""", message, into, seq,
                    senderType, sender, body, java.sql.Timestamp.from(sentAt));
            jdbc.update("UPDATE chat.conversation SET last_message_seq = ?, last_message_at = NOW() WHERE id = ?",
                    seq, into);
        });
        return message;
    }

    /** The author took the message back: soft-deleted, its text no longer shown (kltn-docs 16). */
    public static void takeBack(JdbcTemplate jdbc, TransactionTemplate tx, UUID messageId) {
        tx.executeWithoutResult(s -> jdbc.update("UPDATE chat.message SET deleted_at = NOW() WHERE id = ?", messageId));
    }
}
