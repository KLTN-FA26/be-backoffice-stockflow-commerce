package com.stockflow.chat.internal.domain;

import com.stockflow.common.domain.AggregateRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port for {@link Conversation}, its contexts and its log.
 *
 * <p>{@link #save} stores the conversation only. The log is appended separately ({@link #append}), after the messages
 * of the same use case are stored: a log line can name a message, and the database checks that it exists.</p>
 */
public interface ConversationRepository extends AggregateRepository<Conversation, UUID> {

    /** Reads under the row lock and refreshes: what every write of a conversation (or of a message in it) starts with. */
    Optional<Conversation> findByIdForUpdate(UUID id);

    /**
     * Stamps the conversation as changed at {@code at} although none of its own columns did (a card of it acted on or
     * moved): the row then sorts as the queue's "changed last", and {@code conversation} takes the stamp. Never moves
     * the stamp back.
     */
    void touch(Conversation conversation, java.time.Instant at);

    /**
     * Stores the two "supervisors were told" markers of {@code conversation} and nothing else - in particular not
     * {@code last_modified_at}: the system's own SLA flagging is no one's action on the conversation, so it must not
     * move the row in the queue the staff read newest change first (owner decision CHAT-SORT-0512).
     */
    void saveAlerts(Conversation conversation);

    /**
     * The customer's newest conversation about {@code ref} that has not ended (16 §4.1: reuse an open one); with a null
     * {@code ref}, the newest open <i>general</i> one (CHAT-HOP-DONG D3: opened about no document, whatever was
     * attached to it since - F2).
     */
    Optional<Conversation> findOpenAbout(UUID customerId, ContextRef ref);

    /**
     * The customer's one conversation of {@code projectId} that has not ended, or with null their general one (design
     * §7.0; {@code uk_conversation_open_project}, {@code uk_conversation_open_general} keep it one). Looked up under
     * {@link #lockOpening}, so two writers that find none do not both open one.
     */
    Optional<Conversation> findOpenOfProject(UUID customerId, UUID projectId);

    /**
     * Serialises opening a conversation of {@code customerId} until this transaction ends (CHAT-HOP-DONG D2): a
     * transaction-scoped advisory lock {@code chat-open:<customerId>}, taken before the open ones are looked up and
     * counted, so two opens at once neither both pass the cap nor both open a general conversation. Taken before any
     * conversation row lock ({@code chat/package-info.java}).
     */
    void lockOpening(UUID customerId);

    /**
     * The scope tabs' counts of {@code reader}'s inbox (D12.7), in the read scope, as each tab's list counts them -
     * open conversations, the reader's snoozed ones left out but in {@code snoozed}: one statement.
     */
    InboxCounts inboxCounts(ReadScope scope, UUID reader, Instant now);

    /** {@link #inboxCounts}. */
    record InboxCounts(long mine, long mineWaitingOnSales, long queue, long overdue, long mentions, long snoozed,
                       long escalatedToMe) {
    }

    /** The conversations merged into {@code targetId} (D7), the oldest merge first. */
    List<Conversation> mergedInto(UUID targetId);

    /** Conversations whose agent's reminder is due by {@code now} (D8), at most {@code limit}. */
    List<UUID> snoozeDue(Instant now, int limit);

    /**
     * The customer's conversations, any status, the most recently active first; only those about {@code about}, and
     * only those {@code scope} lets the reader see (the customer's own side reads its own with {@link ReadScope#all}:
     * the customer id is its scope).
     */
    Slice<Conversation> ofCustomer(UUID customerId, ContextRef about, ReadScope scope, int page, int size);

    /**
     * {@link #ofCustomer(UUID, ContextRef, ReadScope, int, int)}, only the conversations of {@code projectId} when it
     * is given, and with {@code generalFirst} the open general conversation ahead of the rest (the customer's list,
     * design §7.0: "Trao đổi chung" always on top, then the projects by their latest activity).
     */
    Slice<Conversation> ofCustomer(UUID customerId, ContextRef about, UUID projectId, ReadScope scope,
                                   boolean generalFirst, int page, int size);

    /** The conversations of {@code ids} that exist, in no particular order; one statement however many. */
    List<Conversation> findAllById(Collection<UUID> ids);

    /**
     * The staff's queue: first those put back because their agent's account stopped working (BR-S08), then the overdue
     * (a late first answer or a late resolution, BR-09), then the most recently active; only what the filter's read
     * scope lets the reader see.
     */
    Slice<Conversation> inbox(InboxFilter filter, Instant now, int page, int size);

    /** Every conversation about {@code ref}, any customer, the newest first, at most {@code limit}. */
    List<Conversation> about(ContextRef ref, int limit);

    List<ConversationContext> contextsOf(UUID conversationId);

    Map<UUID, List<ConversationContext>> contextsOf(Collection<UUID> conversationIds);

    Optional<ConversationContext> findContext(UUID conversationId, ContextRef ref);

    Optional<ConversationContext> findContext(UUID conversationId, UUID contextId);

    ConversationContext attach(ConversationContext context);

    void append(List<LogEntry> entries);

    /** The conversation's log, the oldest first. */
    List<LogEntry> logOf(UUID conversationId);

    /** The customer's most recently active conversation that has not ended, about anything. */
    Optional<Conversation> newestOpenOf(UUID customerId);

    /** The customer's conversations that have not ended, in id order (the order they are locked in). */
    List<UUID> openOf(UUID customerId);

    /** The conversations that have not ended and are {@code agentId}'s, in id order (the order they are locked in). */
    List<UUID> openAssignedTo(UUID agentId);

    /**
     * Per agent with a conversation that has not ended: how many, and how many of them are overdue (BR-09, the queue's
     * own predicate). One grouped statement.
     */
    List<AgentLoad> openLoad(Instant now);

    /** One agent's open conversations (the managers' assignment board, sales-owner plan §10.4). */
    record AgentLoad(UUID agentId, long open, long overdue) {
    }

    /**
     * Records that the chat applied the owner change of {@code customerId} made at {@code changedAt} (BR-S06), unless
     * it did already.
     *
     * @return true the first time; false when that change was applied before (a redelivered event)
     */
    boolean recordOwnerChangeApplied(UUID customerId, Instant changedAt, UUID toUserId, Instant now);

    /** Conversations whose first answer is late and whose supervisors were not told yet (BR-09), at most {@code limit}. */
    List<UUID> firstResponseOverdueUnalerted(Instant now, int limit);

    /**
     * Conversations not resolved by their resolution target whose supervisors were not told yet (BR-09), at most
     * {@code limit}.
     */
    List<UUID> resolutionOverdueUnalerted(Instant now, int limit);

    /** Conversations waiting on the customer since before {@code silentSince}, at most {@code limit} (16 §5). */
    List<UUID> waitingOnCustomerSince(Instant silentSince, int limit);

    /** Resolved or auto-closed conversations whose reopen window ended by {@code now}, at most {@code limit}. */
    List<UUID> pastReopenWindow(Instant now, int limit);

    /**
     * The facts the supervisor's report counts (BR-09: first response, resolution, CSAT), of the conversations opened
     * in {@code [from, to)}, of one agent or all, at most {@code limit}. A merged conversation is left out (D7): its
     * customer's question lives on in the one it went into, and counting the duplicate would show it never answered.
     */
    List<ConversationFacts> openedBetween(Instant from, Instant to, UUID agentId, int limit);

    /** One conversation as the report counts it. */
    record ConversationFacts(UUID id, UUID agentId, Instant createdAt, Instant firstRespondedAt,
                             Instant firstResponseAlertedAt, Instant resolvedAt, Integer csatScore) {
    }
}
