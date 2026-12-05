package com.stockflow.chat.internal.domain;

/**
 * The consequential actions of a conversation, logged with who did them and on which context (kltn-docs 16 BR-01).
 * Mapped {@code EnumType.STRING}; {@code ck_conversation_event_type} holds the same list, package 3's included (cards,
 * CSAT, merging, the SLA alerts), so that package adds no migration.
 */
public enum ConversationEventType {
    OPENED,
    /** Opened by a customer writing after the reopen window of the conversation it continues. */
    CONTINUED,
    CONTEXT_ATTACHED,
    /** No agent was routed: the conversation waits in the queue. */
    QUEUED,
    /** An agent took an unassigned conversation. */
    CLAIMED,
    /** The system or a supervisor gave an unassigned conversation to an agent. */
    ASSIGNED,
    /** The conversation went from one agent to another. */
    TRANSFERRED,
    STATUS_CHANGED,
    /** The agent's first answer (16 BR-09: first response time). */
    FIRST_RESPONSE,
    /** A staff member wrote an internal note (who, and whom it mentions). */
    INTERNAL_NOTE,
    MESSAGE_EDITED,
    MESSAGE_DELETED,
    CARD_SENT,
    CARD_ACTION,
    CARD_STATE_CHANGED,
    CSAT_SUBMITTED,
    MERGED,
    FIRST_RESPONSE_OVERDUE,
    RESOLUTION_OVERDUE,
    /** The agent asked to be reminded (CHAT-HOP-DONG D8). */
    SNOOZED,
    /** The reminder ended: due, the customer wrote, the agent cancelled it, it changed hands, ended or was merged. */
    UNSNOOZED,
    /** An internal question was asked of a named colleague (D4). */
    INTERNAL_REQUEST_OPENED,
    INTERNAL_REQUEST_ANSWERED,
    INTERNAL_REQUEST_WITHDRAWN,
    /**
     * Sales moved a message into a design project's conversation (design §7.0): logged on both, the copy's id on the
     * target, the original's on the source.
     */
    MESSAGE_MOVED,
    /**
     * Chat by deal: Sales tagged a message of no deal afterwards - only its label; the message's id and the deal's key
     * ({@code detail.deal}) are logged. {@code ck_conversation_event_type} holds the same list.
     */
    MESSAGE_TAGGED
}
