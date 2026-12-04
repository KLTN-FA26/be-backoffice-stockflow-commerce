package com.stockflow.chat;

import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.service.ConversationWriter;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.SalesOwnerChangeReason;
import com.stockflow.customer.api.AssignSalesOwnerCommand;
import com.stockflow.customer.api.SalesOwnership;
import com.stockflow.support.Await;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The people and rows the chat's read-scope tests need (role screens §C-C): customers with a portal account, owned
 * through {@code customer :: api} as a manager assigns them, covers, files and queued conversations as the chat stores
 * them. Each call makes new rows, so tests never share an owner or a customer.
 */
final class ChatScopeRows {

    static final Duration WAIT = Duration.ofSeconds(20);

    /** A customer and its portal account. */
    record Portal(UUID customer, UUID account) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final EntityManager entityManager;
    private final SalesOwnership ownership;
    private final SalesOwners owners;
    private final StaffFixtures people;
    private final ConversationWriter writer;
    private final Clock clock;

    ChatScopeRows(ApplicationContext context) {
        this.jdbc = context.getBean(JdbcTemplate.class);
        this.tx = context.getBean(TransactionTemplate.class);
        this.entityManager = context.getBean(EntityManager.class);
        this.ownership = context.getBean(SalesOwnership.class);
        this.clock = context.getBean(Clock.class);
        this.writer = context.getBean(ConversationWriter.class);
        this.owners = new SalesOwners(context);
        this.people = new StaffFixtures(jdbc, tx, entityManager);
    }

    /** A new ACTIVE account holding {@code role}. */
    UUID staff(String role) {
        return people.staff(role);
    }

    /** A new customer with no Sales owner, and its portal account. */
    Portal portal() {
        UUID account = people.staff("CUSTOMER");
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        return new Portal(customer, account);
    }

    /** Gives the customer to {@code owner}, as a manager would, once the chat has applied it. */
    void own(Portal portal, UUID owner) {
        change(portal, owner, null);
    }

    /** Moves the customer to {@code to}, made by {@code by}, once the chat has moved its open conversations. */
    void change(Portal portal, UUID to, UUID by) {
        long before = applied(portal);
        long version = ownership.ownerOf(portal.customer()).orElseThrow().version();
        tx.executeWithoutResult(s -> ownership.assign(new AssignSalesOwnerCommand(portal.customer(), to,
                SalesOwnerChangeReason.WORKLOAD, "read scope test", false, version, by)));
        Await.until("the owner change reaches the chat", WAIT, () -> applied(portal) > before);
    }

    /** {@code standIn} covers for {@code owner} today and tomorrow. */
    void cover(UUID owner, UUID standIn) {
        owners.cover(owner, standIn, today());
    }

    /** Every cover of {@code owner} ends yesterday: the clock is past their last day, as on the day after. */
    void coverEnded(UUID owner) {
        LocalDate today = today();
        tx.executeWithoutResult(s -> jdbc.update("UPDATE identity.staff_cover SET from_date = ?, to_date = ?"
                + " WHERE user_id = ?", today.minusDays(3), today.minusDays(1), owner));
    }

    /**
     * A new conversation of the customer, routed as the portal routes one (the owner, the cover in force, else the
     * queue). Not through {@code POST /chat/me/conversations}, which reuses the customer's open conversation about the
     * same thing: these tests need several open at once. Since owner decision Q8 (V20270301000800) a customer has one
     * open general conversation and one per design project, so a second one is the conversation of a new project.
     */
    UUID openThroughTheRouter(Portal portal) {
        UUID project = generalOpen(portal) ? project(portal) : null;
        return tx.execute(s -> writer.open(portal.customer(), "Hoi Sale", Actor.customer(portal.account()), List.of(),
                null, null, true, project).id());
    }

    /** A new design project of the customer. */
    UUID project(Portal portal) {
        UUID project = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                VALUES (?, ?, ?, ?, 'ACTIVE', NOW())""", project, portal.customer(), portal.account(),
                "Du an " + project.toString().substring(24)));
        return project;
    }

    private boolean generalOpen(Portal portal) {
        return jdbc.queryForObject("SELECT count(*) FROM chat.conversation WHERE customer_id = ? AND project_id IS NULL"
                + " AND status NOT IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED')", Long.class, portal.customer()) > 0;
    }

    /** Sets the account's display name. */
    void name(UUID user, String fullName) {
        tx.executeWithoutResult(s -> jdbc.update("UPDATE identity.app_user SET full_name = ? WHERE id = ?", fullName,
                user));
    }

    /** A file the customer sent into the conversation, stored as the chat stores one; the attachment's id. */
    UUID attachment(UUID conversation, UUID account) {
        UUID message = Identifiers.newId();
        UUID attachment = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            long seq = jdbc.queryForObject("SELECT last_message_seq + 1 FROM chat.conversation WHERE id = ?"
                    + " FOR UPDATE", Long.class, conversation);
            jdbc.update("""
                    INSERT INTO chat.message (id, conversation_id, seq, kind, visibility, sender_type, sender_id,
                                              sent_at, version, created_at)
                    VALUES (?, ?, ?, 'ATTACHMENT', 'CUSTOMER', 'CUSTOMER', ?, NOW(), 0, NOW())""", message,
                    conversation, seq, account);
            jdbc.update("""
                    INSERT INTO chat.message_attachment (id, message_id, message_kind, file_key, original_name,
                                                         content_type, size_bytes, sha256, uploaded_by, version,
                                                         created_at)
                    VALUES (?, ?, 'ATTACHMENT', ?, 'mau.png', 'image/png', 3, ?, ?, 0, NOW())""", attachment,
                    message, "chat-attachments/" + attachment + ".png", "0".repeat(64), account);
            jdbc.update("UPDATE chat.conversation SET last_message_seq = ?, last_message_at = NOW() WHERE id = ?",
                    seq, conversation);
        });
        return attachment;
    }

    /** A conversation of the customer waiting in the queue, as one routed while nobody acted for them. */
    UUID queued(Portal portal) {
        UUID id = Identifiers.newId();
        UUID project = generalOpen(portal) ? project(portal) : null;   // Q8: a second one is a project's
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO chat.conversation (id, customer_id, subject, status, opened_by_type, opened_by,
                                               status_changed_at, first_response_due_at, version, created_at,
                                               project_id, general)
                VALUES (?, ?, 'Hang cho', 'QUEUED', 'CUSTOMER', ?, NOW(), NOW() + INTERVAL '15 minutes', 0, NOW(),
                        ?, ?)""", id, portal.customer(), portal.account(), project, project == null));
        return id;
    }

    UUID agentOf(UUID conversation) {
        return jdbc.queryForObject("SELECT assigned_agent_id FROM chat.conversation WHERE id = ?", UUID.class,
                conversation);
    }

    String statusOf(UUID conversation) {
        return jdbc.queryForObject("SELECT status FROM chat.conversation WHERE id = ?", String.class, conversation);
    }

    long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    LocalDate today() {
        return BusinessCalendar.date(clock.instant());
    }

    private long applied(Portal portal) {
        return jdbc.queryForObject("SELECT count(*) FROM chat.sales_owner_change_applied WHERE customer_id = ?",
                Long.class, portal.customer());
    }
}
