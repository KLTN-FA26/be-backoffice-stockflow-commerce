package com.stockflow.chat.internal.domain;

import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * What the staff's queue shows (16 §4.1, BR-09; CHAT-HOP-DONG D8, D12). Every condition given must hold.
 *
 * @param statuses    the statuses shown; empty means every status but the ended ones - or every status at all when
 *                    {@code unreadBy} is set, because the badge ({@code GET /chat/unread-count}) counts an unread
 *                    message wherever it is, and the unread view must list exactly what the badge counts
 * @param assignedTo  only this agent's conversations; null for anyone's
 * @param unassigned  only those nobody has
 * @param overdue     only those whose first answer or resolution is late (BR-09)
 * @param customerId  only this customer's; null for every customer's
 * @param about       only those about this document; null for any
 * @param scope       the conversations the reader may read (role screens §C-C); never null - there is no default scope
 * @param unreadBy    only those in which this staff member has an unread message, counted as the badge counts them;
 *                    null for no such condition
 * @param awaiting    only the open ones waiting for this staff member's answer ({@link AwaitingReply}); null for no
 *                    such condition
 * @param sort        the order (D12.1); never null
 * @param snoozed     the caller's own snoozes (D8): hidden by default, or the only ones shown; never null
 * @param viewer      the staff member looking, whose snoozes {@code snoozed} means; null for nobody (a count)
 * @param mentionedTo only those with a note mentioning this staff member after their read marker (D12.5); null for no
 *                    such condition
 * @param waitingOn   only those waiting on one of these (D12.1); empty for any
 * @param escalatedTo only the escalated ones naming this supervisor (D6); null for no such condition
 */
public record InboxFilter(Set<ConversationStatus> statuses, UUID assignedTo, boolean unassigned, boolean overdue,
                          UUID customerId, ContextRef about, ReadScope scope, UUID unreadBy, AwaitingReply awaiting,
                          Sort sort, Snoozed snoozed, UUID viewer, UUID mentionedTo,
                          Set<Conversation.WaitingOn> waitingOn, UUID escalatedTo, UUID projectId) {

    /** The queue's orders (D12.1). */
    public enum Sort {
        /**
         * The row changed last first - {@code coalesce(last_modified_at, created_at)}, the list default of the whole
         * back office (owner decision SORT-COL-0303): a message, a claim, a status change or any other edit of the
         * conversation moves it to the top.
         */
        UPDATED,
        /** Requeued first, then overdue, then the most recently active: the queue as it always was. */
        PRIORITY,
        /**
         * The conversation that has waited longest first - by the badge's own time, {@link Conversation#waitingOn}
         * (G6), an unclaimed one included - those waiting on the customer or on nobody last, then {@link #PRIORITY}.
         */
        WAITING_LONGEST,
        /** The most recently active first. */
        RECENT
    }

    /**
     * The order of every tab of the queue when the caller names none - ONE constant: {@link Sort#UPDATED} (the row
     * changed last first, owner decisions SORT-COL-0303 and CHAT-SORT-0512) or {@link Sort#RECENT} (the last message first). The client has
     * the same constant ({@code CHAT_DEFAULT_SORT}).
     */
    public static final Sort DEFAULT_SORT = Sort.UPDATED;

    /** The caller's own snoozes in a list (D8). */
    public enum Snoozed {
        /** Hidden: the default, so a snoozed conversation leaves the agent's lists until it wakes. */
        EXCLUDE,
        /** Only them: the "Đã hẹn" scope. */
        ONLY,
        /** Shown like any other. */
        INCLUDE
    }

    /**
     * "Khách đang chờ trả lời" (the Sales home tile, KE-HOACH §2.3; CHAT-HOP-DONG D12.1): an open conversation the
     * reader answers for - assigned to them, or of a customer they own or cover today (QUYET-DINH B4: not the customers
     * nobody owns, which are everyone's) - whose customer's last message nobody answered yet
     * ({@code awaiting_reply_since}). It used to mean a customer message the reader had not <i>read</i> (F9), so opening
     * a conversation dropped it from the tile though nobody had answered.
     *
     * @param reader    the staff member
     * @param customers the customers {@code reader} owns or covers today; empty for none
     */
    public record AwaitingReply(UUID reader, Set<UUID> customers) {

        public AwaitingReply {
            Objects.requireNonNull(reader, "reader");
            customers = customers == null ? Set.of() : Set.copyOf(customers);
        }
    }

    /** Every condition but {@link #awaiting} and those of D8/D12: the queue as it was before the tile. */
    public InboxFilter(Set<ConversationStatus> statuses, UUID assignedTo, boolean unassigned, boolean overdue,
                       UUID customerId, ContextRef about, ReadScope scope, UUID unreadBy) {
        this(statuses, assignedTo, unassigned, overdue, customerId, about, scope, unreadBy, null);
    }

    /** Without the conditions of D8 and D12: in the default order (newest change first), nobody's snoozes hidden. */
    public InboxFilter(Set<ConversationStatus> statuses, UUID assignedTo, boolean unassigned, boolean overdue,
                       UUID customerId, ContextRef about, ReadScope scope, UUID unreadBy, AwaitingReply awaiting) {
        this(statuses, assignedTo, unassigned, overdue, customerId, about, scope, unreadBy, awaiting, DEFAULT_SORT,
                Snoozed.INCLUDE, null, null, Set.of(), null, null);
    }

    public InboxFilter {
        Objects.requireNonNull(scope, "A staff list states its read scope");
        sort = sort == null ? DEFAULT_SORT : sort;
        snoozed = snoozed == null || viewer == null ? Snoozed.INCLUDE : snoozed;
        waitingOn = waitingOn == null ? Set.of() : Set.copyOf(waitingOn);
        if (statuses == null || statuses.isEmpty()) {
            Set<ConversationStatus> shown = EnumSet.noneOf(ConversationStatus.class);
            for (ConversationStatus status : ConversationStatus.values()) {
                if (unreadBy != null || !status.isEnded()) {
                    shown.add(status);
                }
            }
            statuses = Set.copyOf(shown);
        } else {
            statuses = Set.copyOf(statuses);
        }
    }
}
