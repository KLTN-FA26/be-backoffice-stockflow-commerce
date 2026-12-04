package com.stockflow.chat.internal.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * The eleven states of a conversation and the moves between them, kltn-docs 16 §5. Mapped {@code EnumType.STRING}.
 *
 * <p>The move table is stated here and again in {@code chat.check_conversation_lifecycle()} (V20261124000300,
 * V20270128000200), the database's last word on it; the two must agree, and {@code ConversationLifecycleTest} sweeps
 * every pair. Who may make a move - the customer, the agent, the supervisor, the system - is {@link Conversation}'s
 * business, not this table's. The move back to QUEUED from an open state is the system's alone, when the agent's
 * account stops working (BR-S08, {@link Conversation#requeueFrom}); the database accepts it only with the conversation
 * flagged ({@code requeued_at}).</p>
 */
public enum ConversationStatus {

    /** Just opened; no agent yet. */
    NEW,
    /**
     * Waiting for an agent: the customer has no Sales owner at work (16 §4.1), or the agent's account was locked or
     * disabled while the conversation was open (BR-S08, flagged first in the queue).
     */
    QUEUED,
    /** An agent has it and has not answered yet. */
    ASSIGNED,
    /** Both sides are talking. */
    ACTIVE,
    /** The agent waits for the customer (a design to resubmit, a quote to accept, a contract to send back...). */
    WAITING_ON_CUSTOMER,
    /**
     * The agent waits for a colleague they asked a question (CHAT-HOP-DONG D4): at least one internal question is open
     * ({@code tg_conversation_waiting_on_internal}); the customer writing brings it back to ACTIVE (D5).
     */
    WAITING_ON_INTERNAL,
    /** Beyond the agent's authority (a discount over their limit, compensation): with the chat supervisor. */
    ESCALATED,
    /** Dealt with. The customer may still write again until the reopen window ends. */
    RESOLVED,
    /** The customer wrote again after it was resolved or auto-closed. */
    REOPENED,
    /** Closed because the customer stayed silent too long; reopens like a resolved one. */
    AUTO_CLOSED,
    /** Closed for good: the reopen window passed. A later word of the customer is a new conversation. */
    CLOSED;

    private static final Map<ConversationStatus, Set<ConversationStatus>> MOVES = Map.ofEntries(
            Map.entry(NEW, EnumSet.of(QUEUED, ASSIGNED)),
            Map.entry(QUEUED, EnumSet.of(ASSIGNED)),
            Map.entry(ASSIGNED, EnumSet.of(ACTIVE, QUEUED)),
            Map.entry(ACTIVE, EnumSet.of(WAITING_ON_CUSTOMER, WAITING_ON_INTERNAL, ESCALATED, RESOLVED, QUEUED)),
            Map.entry(WAITING_ON_CUSTOMER, EnumSet.of(ACTIVE, AUTO_CLOSED, QUEUED)),
            Map.entry(WAITING_ON_INTERNAL, EnumSet.of(ACTIVE, QUEUED)),
            Map.entry(ESCALATED, EnumSet.of(ACTIVE, RESOLVED, QUEUED)),
            Map.entry(RESOLVED, EnumSet.of(REOPENED, CLOSED)),
            Map.entry(REOPENED, EnumSet.of(ACTIVE, QUEUED)),
            Map.entry(AUTO_CLOSED, EnumSet.of(REOPENED, CLOSED)),
            Map.entry(CLOSED, EnumSet.noneOf(ConversationStatus.class)));

    /** The states this one may move to (16 §5); empty for CLOSED. */
    public Set<ConversationStatus> next() {
        return Set.copyOf(MOVES.get(this));
    }

    public boolean canMoveTo(ConversationStatus target) {
        return target != null && MOVES.get(this).contains(target);
    }

    /** Resolved, auto-closed or closed: nobody is working on it. */
    public boolean isEnded() {
        return this == RESOLVED || this == AUTO_CLOSED || this == CLOSED;
    }

    /** The states that always have an agent on them ({@code ck_conversation_agent}). */
    public boolean needsAgent() {
        return this == ASSIGNED || this == ACTIVE || this == WAITING_ON_CUSTOMER || this == WAITING_ON_INTERNAL
                || this == ESCALATED;
    }

    /**
     * Whether a merge may close a conversation in this state (CHAT-HOP-DONG D7): every state that has not ended. The
     * merge is a move of its own, outside {@link #next()} - like the system's move back to the queue - and the database
     * accepts it only with {@code merged_into_id} naming an open, unmerged conversation of the same customer
     * ({@code check_conversation_lifecycle}, V20270210000100).
     */
    public boolean closesByMerge() {
        return !isEnded();
    }

    /** The states a conversation can be born in ({@code check_conversation_lifecycle} on INSERT). */
    public boolean isInitial() {
        return this == NEW || this == QUEUED || this == ASSIGNED;
    }
}
