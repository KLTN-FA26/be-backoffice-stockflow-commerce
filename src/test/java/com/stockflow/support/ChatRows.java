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
     * {@code customerId}, about {@code orderId} or about no order when it is null (the customer's open general
     * conversation, if any, is closed first: see {@link #openGeneral}). Returns the message.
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
        openGeneral(jdbc, tx, conversation, customerId, orderId, "Lich giao");
        // The chat's listeners may still be writing a card into the customer's conversations: a deadlock between them
        // and this insert loses this transaction, which is written again whole.
        for (int attempt = 1; ; attempt++) {
            try {
                writeMessage(jdbc, tx, conversation, message, sender, senderType, body, sentAt);
                return message;
            } catch (org.springframework.dao.PessimisticLockingFailureException deadlock) {
                if (attempt == 5) {
                    throw deadlock;
                }
            }
        }
    }

    private static void writeMessage(JdbcTemplate jdbc, TransactionTemplate tx, UUID conversation, UUID message,
                                     UUID sender, String senderType, String body, Instant sentAt) {
        tx.executeWithoutResult(s -> {
            if (sender != null) {
                jdbc.update("""
                        INSERT INTO identity.app_user (id, username, email, password_hash, status, version, created_at)
                        VALUES (?, ?, ?, '!test-no-login', 'ACTIVE', 0, NOW())""", sender, "chat-" + sender,
                        "chat-" + sender + "@example.com");
            }
            jdbc.update("""
                    INSERT INTO chat.message (id, conversation_id, seq, sender_type, sender_id, body, sent_at, version,
                                              created_at)
                    VALUES (?, ?, 1, ?, ?, ?, ?, 0, NOW())""", message, conversation,
                    senderType, sender, body, java.sql.Timestamp.from(sentAt));
            jdbc.update("UPDATE chat.conversation SET last_message_seq = 1, last_message_at = NOW() WHERE id = ?",
                    conversation);
        });
    }

    /**
     * Opens {@code conversation}, a new general conversation of the customer about {@code orderId} (or about none),
     * with no message yet. A customer has one open general conversation since V20270301000800, so the one it has open
     * is closed first, as rows (the lifecycle trigger is not what is under test): a fixture's message stays in a
     * conversation of its own. The consent rules (kltn-docs 17 BR-28) take a message of any of the customer's
     * conversations, whatever order it was opened about. The chat's own listeners may
     * open one at the same moment (a card of a document of no design project goes to the general conversation), so a
     * clash with one is closed and the conversation written again. The listeners still at work on events naming the
     * customer are let finish first (for a while, no longer), so none of their cards lands in this conversation - those
     * of events naming one of the customer's production orders too: {@code ProductionOrderSent} and the other production
     * progress events carry no customer id, and their card (ChatCardListener) is written to the customer's conversations.
     */
    public static void openGeneral(JdbcTemplate jdbc, TransactionTemplate tx, UUID conversation, UUID customerId,
                                   UUID orderId, String subject) {
        try {
            Await.until("listeners of events naming the customer", java.time.Duration.ofSeconds(10),
                    () -> jdbc.queryForObject("""
                            SELECT count(*) FROM event_publication e
                             WHERE e.completion_date IS NULL
                               AND (e.serialized_event LIKE ?
                                    OR EXISTS (SELECT 1 FROM ordering.production_order p
                                                WHERE p.customer_id = ?
                                                  AND e.serialized_event LIKE '%' || p.id::text || '%'))""",
                            Long.class, "%" + customerId + "%", customerId) == 0);
        } catch (AssertionError stillPending) {
            // A publication left incomplete by a listener that failed: nothing more to wait for.
        }
        for (int attempt = 1; ; attempt++) {
            try {
                tx.executeWithoutResult(s -> {
                    jdbc.execute("SET LOCAL session_replication_role = replica");
                    jdbc.update("""
                            UPDATE chat.conversation SET status = 'CLOSED', closed_at = NOW(), status_changed_at = NOW()
                             WHERE customer_id = ? AND project_id IS NULL
                               AND status NOT IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED')""", customerId);
                    jdbc.execute("SET LOCAL session_replication_role = origin");
                    jdbc.update("""
                            INSERT INTO chat.conversation (id, customer_id, order_id, subject, status, opened_by_type,
                                                           status_changed_at, version, created_at)
                            VALUES (?, ?, ?, ?, 'QUEUED', 'CUSTOMER', NOW(), 0, NOW())""",
                            conversation, customerId, orderId, subject);
                });
                return;
            } catch (org.springframework.dao.DuplicateKeyException clash) {
                if (attempt == 5) {
                    throw clash;
                }
            }
        }
    }

    /** The author took the message back: soft-deleted, its text no longer shown (kltn-docs 16). */
    public static void takeBack(JdbcTemplate jdbc, TransactionTemplate tx, UUID messageId) {
        tx.executeWithoutResult(s -> jdbc.update("UPDATE chat.message SET deleted_at = NOW() WHERE id = ?", messageId));
    }
}
