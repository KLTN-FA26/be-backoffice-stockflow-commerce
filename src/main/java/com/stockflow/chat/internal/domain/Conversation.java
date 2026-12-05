package com.stockflow.chat.internal.domain;

import com.stockflow.common.domain.AggregateRoot;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * <b>A conversation between a customer and Sales</b> (kltn-docs 16): its state of §5, the agent on it, its clocks
 * (first response and resolution, BR-09; the reopen window) and the sequence its messages are numbered by.
 *
 * <p>Every move goes through one method that checks {@link ConversationStatus#canMoveTo} - the table the database's
 * {@code tg_conversation_lifecycle} states again - and writes the line of the log BR-01 asks for. The methods say who
 * may make each move: the customer reopens by writing, only a supervisor brings one back from an escalation, only the
 * system routes, auto-closes and closes.</p>
 *
 * <p><b>Who answers, who steers</b> (CHAT-HOP-DONG D6.3, 16 BR-12 "Chỉ agent đang được giao hội thoại trả lời
 * khách"). Two rules, where there used to be one "in charge" that let any chat supervisor answer any conversation
 * (F20): {@link #answers} - the assigned agent; a supervisor only on a conversation escalated to them (or to nobody: a
 * legacy row) or one with no agent, else they take it over first ({@code POST .../assignment} to themselves) - and
 * {@link #steers} - the assigned agent or any supervisor: status moves, hand-overs, merges, internal questions. While a
 * conversation is ESCALATED its agent may still answer (F34).</p>
 *
 * <p><b>Waiting.</b> {@link #awaitingReplySince} is the first customer message no customer-visible staff message has
 * answered yet (D12.1): "awaiting reply" means unanswered, not unread (F9). WAITING_ON_INTERNAL needs an open internal
 * question (D4; checked again by {@code tg_conversation_waiting_on_internal} at commit), and a customer writing brings
 * it back to ACTIVE (D5). A snooze ({@link #snooze}, D8) is the agent's own reminder: it changes no status and stops no
 * clock, and anything that changes the conversation's hands or ends it clears it.</p>
 *
 * <p>The two clocks of BR-09 run from the moment the customer asks something (the caller works out their due times in
 * business hours, {@link Due}): the first answer's stops at the first answer, the resolution's at RESOLVED. A
 * conversation the customer reopens is a new question to resolve, so its resolution clock starts again; the first
 * answer was given once and is not owed again.</p>
 *
 * <p>Messages are not loaded with it. A message is numbered here ({@code accept*Message} returns its sequence) under
 * the conversation's row lock, which is what makes the numbering gapless and a retried send find its first attempt.</p>
 */
public final class Conversation extends AggregateRoot {

    /** {@code chat.conversation.csat_comment}. */
    public static final int MAX_CSAT_COMMENT = 2000;

    /** The log's note on a conversation put back in the queue (BR-S08). A stored note, like every log note: English. */
    public static final String REQUEUED_NOTE = "The agent's account was locked or disabled: back to the queue";

    /**
     * When a customer asking at a moment is due their first answer and the resolution of what they asked (BR-09),
     * worked out by the caller in business hours. Either may be null: that clock does not start.
     */
    public record Due(Instant firstResponse, Instant resolution) {

        /** No clock starts: a conversation the system opens for a card nobody asked a question about. */
        public static final Due NONE = new Due(null, null);
    }

    /** Everything the aggregate holds, for the repository to store and restore. */
    public record Snapshot(UUID id, UUID customerId, UUID orderId, String subject, ConversationStatus status,
                           SenderType openedByType, UUID openedBy, UUID assignedAgentId, Instant assignedAt,
                           Instant statusChangedAt, Instant firstResponseDueAt, Instant firstRespondedAt,
                           Instant firstResponseAlertedAt, Instant resolutionDueAt, Instant resolutionAlertedAt,
                           String escalationReason, UUID escalatedToId, Instant resolvedAt, UUID resolvedBy,
                           Instant autoClosedAt, Instant closedAt, Instant reopenUntil,
                           Instant lastCustomerMessageAt, Instant lastMessageAt, long lastMessageSeq,
                           Integer csatScore, String csatComment, Instant csatSubmittedAt, UUID continuedFromId,
                           UUID mergedIntoId, Instant requeuedAt, UUID projectId, Instant awaitingReplySince,
                           Instant escalatedAt, Instant snoozedUntil, UUID snoozedBy, Instant mergedAt, UUID mergedBy,
                           Instant createdAt, Instant modifiedAt, long version) {
    }

    /** What a staff member's merge reads off a conversation before the merge changes it (D7 step 6). */
    public record MergeFacts(Instant awaitingReplySince, Instant resolutionDueAt) {
    }

    /**
     * Who or what the conversation waits for now (D12.1): the pure derivation the views and the list show.
     *
     * @param since when that wait began; null for {@link WaitingOn#NONE}
     * @param who   the person waited for when one is known (the agent, the colleague asked, the supervisor); else null
     */
    public record Waiting(WaitingOn on, Instant since, UUID who) {

        static final Waiting NONE = new Waiting(WaitingOn.NONE, null, null);
    }

    /** Whom a conversation waits on (D12.1): the view's {@code waitingOn}. */
    public enum WaitingOn {
        /** Nobody has it yet: any salesperson, or a supervisor assigning it. */
        SALES_CLAIM,
        /** The agent: the customer's last message is unanswered, or the agent has not answered at all yet. */
        SALES,
        /** The customer. */
        CUSTOMER,
        /** A colleague asked an internal question (D4). */
        INTERNAL,
        /** The supervisor it was escalated to (D6). */
        SUPERVISOR,
        /** Nobody in particular. */
        NONE
    }

    /** The log's note on a conversation the customer's message brought back from waiting (D5). Stored: English. */
    public static final String CUSTOMER_WROTE_NOTE = "The customer wrote again";

    /** Why a snooze ended, as the UNSNOOZED log line keeps it (D8). */
    public static final String WAKE_DUE = "DUE";
    public static final String WAKE_CUSTOMER_WROTE = "CUSTOMER_WROTE";
    public static final String WAKE_BY_AGENT = "BY_AGENT";
    public static final String WAKE_HANDED_OVER = "HANDED_OVER";
    public static final String WAKE_ENDED = "ENDED";
    public static final String WAKE_MERGED = "MERGED";

    private final UUID id;
    private final UUID customerId;
    private final UUID orderId;
    private final String subject;
    private final SenderType openedByType;
    private final UUID openedBy;
    private final UUID continuedFromId;
    private final Instant createdAt;
    /** When the row was last stamped as changed; null for one never changed since it was created. */
    private Instant modifiedAt;
    private final long version;
    private ConversationStatus status;
    private UUID assignedAgentId;
    private Instant assignedAt;
    private Instant statusChangedAt;
    private Instant firstResponseDueAt;
    private Instant firstRespondedAt;
    private Instant firstResponseAlertedAt;
    private Instant resolutionDueAt;
    private Instant resolutionAlertedAt;
    private String escalationReason;
    private UUID escalatedToId;
    private Instant resolvedAt;
    private UUID resolvedBy;
    private Instant autoClosedAt;
    private Instant closedAt;
    private Instant reopenUntil;
    private Instant lastCustomerMessageAt;
    private Instant lastMessageAt;
    private long lastMessageSeq;
    private Integer csatScore;
    private String csatComment;
    private Instant csatSubmittedAt;
    private UUID mergedIntoId;
    private Instant requeuedAt;
    private final UUID projectId;
    private Instant awaitingReplySince;
    private Instant escalatedAt;
    private Instant snoozedUntil;
    private UUID snoozedBy;
    private Instant mergedAt;
    private UUID mergedBy;
    private final List<LogEntry> log = new ArrayList<>();

    private Conversation(Snapshot s) {
        this.id = Objects.requireNonNull(s.id(), "id");
        this.customerId = Objects.requireNonNull(s.customerId(), "customerId");
        this.orderId = s.orderId();
        this.subject = s.subject();
        this.status = Objects.requireNonNull(s.status(), "status");
        this.openedByType = Objects.requireNonNull(s.openedByType(), "openedByType");
        this.openedBy = s.openedBy();
        this.assignedAgentId = s.assignedAgentId();
        this.assignedAt = s.assignedAt();
        this.statusChangedAt = s.statusChangedAt();
        this.firstResponseDueAt = s.firstResponseDueAt();
        this.firstRespondedAt = s.firstRespondedAt();
        this.firstResponseAlertedAt = s.firstResponseAlertedAt();
        this.resolutionDueAt = s.resolutionDueAt();
        this.resolutionAlertedAt = s.resolutionAlertedAt();
        this.escalationReason = s.escalationReason();
        this.escalatedToId = s.escalatedToId();
        this.resolvedAt = s.resolvedAt();
        this.resolvedBy = s.resolvedBy();
        this.autoClosedAt = s.autoClosedAt();
        this.closedAt = s.closedAt();
        this.reopenUntil = s.reopenUntil();
        this.lastCustomerMessageAt = s.lastCustomerMessageAt();
        this.lastMessageAt = s.lastMessageAt();
        this.lastMessageSeq = s.lastMessageSeq();
        this.csatScore = s.csatScore();
        this.csatComment = s.csatComment();
        this.csatSubmittedAt = s.csatSubmittedAt();
        this.continuedFromId = s.continuedFromId();
        this.mergedIntoId = s.mergedIntoId();
        this.requeuedAt = s.requeuedAt();
        this.projectId = s.projectId();
        this.awaitingReplySince = s.awaitingReplySince();
        this.escalatedAt = s.escalatedAt();
        this.snoozedUntil = s.snoozedUntil();
        this.snoozedBy = s.snoozedBy();
        this.mergedAt = s.mergedAt();
        this.mergedBy = s.mergedBy();
        this.createdAt = s.createdAt();
        this.modifiedAt = s.modifiedAt();
        this.version = s.version();
    }

    /** As stored. */
    public static Conversation restore(Snapshot snapshot) {
        return new Conversation(snapshot);
    }

    /**
     * A new conversation of {@code customerId}, NEW until it is routed (16 §4.1 step 1). Its first answer is due
     * {@code firstResponseTarget} from now (BR-09).
     *
     * @param continuedFromId the ended conversation this one continues (the customer wrote after its reopen window);
     *                        null for a fresh one
     * @param orderId         the order it was opened about, when opened from an order (a legacy column; no rule reads
     *                        it since a conversation lives long - the consent check takes any of the customer's
     *                        conversations, 17 BR-28); null otherwise
     */
    public static Conversation open(UUID id, UUID customerId, String subject, UUID orderId, Actor opener,
                                    UUID continuedFromId, Instant now, Duration firstResponseTarget) {
        return open(id, customerId, subject, orderId, opener, continuedFromId, now, now.plus(firstResponseTarget));
    }

    /**
     * A new conversation whose first answer is due at {@code firstResponseDueAt} - worked out in business hours by the
     * caller (16 §4.1 step 3) - or not due at all yet: a conversation the system opens to carry a card nobody asked a
     * question about (an invoice issued, a parcel shipped) starts its clock when the customer first writes
     * ({@link #acceptCustomerMessage(Actor, Instant, Instant)}), so it is never "overdue" for an answer to nothing.
     */
    public static Conversation open(UUID id, UUID customerId, String subject, UUID orderId, Actor opener,
                                    UUID continuedFromId, Instant now, Instant firstResponseDueAt) {
        return open(id, customerId, subject, orderId, opener, continuedFromId, now, new Due(firstResponseDueAt, null));
    }

    /**
     * A new conversation whose first answer and resolution are due as {@code due} says (16 §4.1 step 3, BR-09); with
     * {@link Due#NONE} neither clock runs until the customer first writes.
     */
    public static Conversation open(UUID id, UUID customerId, String subject, UUID orderId, Actor opener,
                                    UUID continuedFromId, Instant now, Due due) {
        return open(id, customerId, subject, orderId, opener, continuedFromId, now, due, null);
    }

    /**
     * {@link #open(UUID, UUID, String, UUID, Actor, UUID, Instant, Due)} in the scope of a design project: the one open
     * conversation of the customer about that project (owner decision Q8 of 2026-12-03, design §7.0), or with null the
     * customer's general conversation. Fixed here for good ({@code tg_conversation_project}): a card
     * of another project never moves a conversation, it goes to that project's own one.
     */
    public static Conversation open(UUID id, UUID customerId, String subject, UUID orderId, Actor opener,
                                    UUID continuedFromId, Instant now, Due due, UUID projectId) {
        if (opener.isCustomer() || opener.isStaff()) {
            Objects.requireNonNull(opener.userId(), "opener");
        }
        String title = subject == null || subject.isBlank() ? null : subject.strip();
        if (title != null && title.length() > 300) {
            title = title.substring(0, 300);
        }
        Conversation c = new Conversation(new Snapshot(id, customerId, orderId, title, ConversationStatus.NEW,
                opener.type(), opener.userId(), null, null, now, due.firstResponse(), null, null, due.resolution(),
                null, null, null, null, null, null, null, null, null, null, 0, null, null, null, continuedFromId, null,
                null, projectId, null, null, null, null, null, null, now, null, 0));
        c.record(continuedFromId == null ? ConversationEventType.OPENED : ConversationEventType.CONTINUED, opener, now,
                null, null, null, continuedFromId == null ? null : "{\"continuedFrom\":\"" + continuedFromId + "\"}");
        return c;
    }

    /**
     * Routes a new conversation (16 §4.1 step 2): to {@code agentId} when one was found, to the queue otherwise. Done by
     * the system in the transaction that opened it; package 3's router decides who.
     */
    public void route(UUID agentId, Instant now) {
        requireStatus(ConversationStatus.NEW);
        if (agentId == null) {
            move(ConversationStatus.QUEUED, Actor.system(), now, null);
            record(ConversationEventType.QUEUED, Actor.system(), now, null, null, null, null);
            return;
        }
        giveTo(agentId, now);
        move(ConversationStatus.ASSIGNED, Actor.system(), now, null);
        record(ConversationEventType.ASSIGNED, Actor.system(), now, null, agentId, null, null);
    }

    /**
     * An agent takes a conversation nobody has (16 §4.1 step 2: "agent rảnh"). A new or queued one becomes ASSIGNED; a
     * reopened one that lost its agent keeps its status. Taking one that is already the caller's changes nothing: a
     * retried claim, or one that lost the race to the owner change it caused (BR-S05: the claimer's other conversations
     * of the customer follow them after commit).
     *
     * @return whether the conversation was taken now; false when it was the caller's already
     * @throws BusinessException {@code CHAT_ALREADY_ASSIGNED} when someone else has it; {@code CHAT_CONVERSATION_ENDED}
     *                           for a closed one
     */
    public boolean claim(Actor agent, Instant now) {
        requireStaff(agent);
        requireNotClosed();
        if (agent.userId().equals(assignedAgentId)) {
            return false;
        }
        if (assignedAgentId != null) {
            throw new BusinessException(ErrorCode.CHAT_ALREADY_ASSIGNED);
        }
        giveTo(agent.userId(), now);
        if (status == ConversationStatus.NEW || status == ConversationStatus.QUEUED) {
            move(ConversationStatus.ASSIGNED, agent, now, null);
        }
        record(ConversationEventType.CLAIMED, agent, now, null, agent.userId(), null, null);
        return true;
    }

    /**
     * The customer's Sales owner changed (BR-S06, 16 BR-14): the system hands the conversation to the new owner, with
     * the change written on its log line. It keeps its status (16 §5: only the agent changes); a queued one is ASSIGNED,
     * since a conversation with an agent is never in the queue. Not done to an ended one, nor to one that is already
     * the owner's.
     *
     * @param note       why, for the log line (the change's reason); may be null
     * @param detailJson what the log line keeps besides (the change's owners and reason); may be null
     * @return whether it moved
     */
    public boolean followOwner(UUID ownerId, String note, String detailJson, Instant now) {
        Objects.requireNonNull(ownerId, "ownerId");
        if (status.isEnded() || ownerId.equals(assignedAgentId)) {
            return false;
        }
        UUID previous = assignedAgentId;
        giveTo(ownerId, now);
        if (status == ConversationStatus.NEW || status == ConversationStatus.QUEUED) {
            move(ConversationStatus.ASSIGNED, Actor.system(), now, null);
        }
        record(previous == null ? ConversationEventType.ASSIGNED : ConversationEventType.TRANSFERRED, Actor.system(),
                now, null, ownerId, note, detailJson);
        return true;
    }

    /**
     * Whether someone was given the conversation after {@code at} - claimed, taken over, transferred, routed: a hand-over
     * newer than an owner change made at {@code at}. That change, applied late by its after-commit listener (a busy
     * executor, a redelivery), must not undo it: a supervisor who took the conversation over (D6.3) would find it
     * silently handed back to the owner. The owner's own claim is no newer than the change it makes (same transaction,
     * the change stamped after it), and a conversation already the owner's has nothing to follow anyway.
     */
    public boolean givenAfter(Instant at) {
        return assignedAgentId != null && assignedAt != null && assignedAt.isAfter(at);
    }

    /**
     * The account of the agent on it was locked or disabled (BR-S08, 16 BR-14): an open conversation goes back to the
     * queue whatever its state, flagged so it is shown first ({@link #requeuedAt}), with its contexts, notes and log -
     * they are the conversation's. Whoever takes it next clears the flag. Nothing happens to an ended conversation (it
     * has nobody to wait for) nor to one that is not {@code agentId}'s: a redelivered event finds nothing left to do.
     *
     * @return whether it went back to the queue
     */
    public boolean requeueFrom(UUID agentId, Instant now) {
        if (agentId == null || !agentId.equals(assignedAgentId) || status.isEnded()) {
            return false;
        }
        clearSnooze(Actor.system(), WAKE_HANDED_OVER, now);
        assignedAgentId = null;
        assignedAt = null;
        requeuedAt = now;
        move(ConversationStatus.QUEUED, Actor.system(), now, REQUEUED_NOTE);
        record(ConversationEventType.QUEUED, Actor.system(), now, null, null, REQUEUED_NOTE,
                "{\"previousAgent\":\"" + agentId + "\",\"reason\":\"AGENT_DEACTIVATED\"}");
        return true;
    }

    /**
     * The customer reopened the conversation (16 §5): it goes back to whoever looks after the customer now, not to
     * whoever had it when it ended. An ended conversation is left out when the owner changes ({@link #followOwner})
     * and when its agent's account stops working ({@link #requeueFrom}), so the agent it kept may be someone who no
     * longer looks after the customer - a former owner after a transfer - or nobody at all - a locked account. Done by
     * the system, after the reopening is stored (the database judges one move at a time):
     * <ul>
     *   <li>the customer's acting salesperson (owner or cover, who answers customers) gets it, keeping REOPENED;</li>
     *   <li>with none, an agent who no longer answers customers gives it back to the queue, flagged first as
     *       {@link #requeueFrom} does (BR-S08);</li>
     *   <li>with none, an agent who still answers keeps it: the customer has nobody else (a manager who served a
     *       customer without an owner, say), and the queue would take it from the one person who knows it.</li>
     * </ul>
     *
     * @param actingAgent    the customer's acting salesperson who answers customers; null when there is none
     * @param agentAnswers   whether the agent on it still answers customers
     * @return whether it changed hands
     */
    public boolean rerouteOnReopen(UUID actingAgent, boolean agentAnswers, Instant now) {
        if (status != ConversationStatus.REOPENED) {
            return false;
        }
        UUID previous = assignedAgentId;
        if (actingAgent != null) {
            if (actingAgent.equals(previous)) {
                return false;
            }
            giveTo(actingAgent, now);
            record(previous == null ? ConversationEventType.ASSIGNED : ConversationEventType.TRANSFERRED,
                    Actor.system(), now, null, actingAgent, REOPEN_REROUTED_NOTE, previous == null ? null
                            : "{\"previousAgent\":\"" + previous + "\",\"reason\":\"REOPENED\"}");
            return true;
        }
        return previous != null && !agentAnswers && requeueFrom(previous, now);
    }

    /** The log's note on a reopened conversation handed to whoever looks after the customer now. English, stored. */
    public static final String REOPEN_REROUTED_NOTE = "Reopened: handed to whoever looks after the customer now";

    /**
     * Hands the conversation to {@code agentId}: a supervisor assigns one nobody has (16 §2), the agent in charge or a
     * supervisor transfers one to a colleague (16 edge case "agent nghỉ": everything goes with it - context, notes,
     * history - because they are the conversation's, not the agent's). Whether {@code agentId} answers customers at
     * all is the caller's check.
     *
     * @throws BusinessException {@code CHAT_NOT_ASSIGNEE} for anyone else; {@code CHAT_CONVERSATION_ENDED} for a
     *                           closed conversation; {@code VALIDATION_FAILED} when it is already theirs
     */
    public void handTo(Actor by, UUID agentId, String note, Instant now) {
        requireStaff(by);
        requireNotClosed();
        Objects.requireNonNull(agentId, "agentId");
        if (agentId.equals(assignedAgentId)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The conversation is already theirs").localized("refusal.chat.alreadyTheirs");
        }
        UUID previous = assignedAgentId;
        if (previous == null) {
            if (!by.supervisor()) {
                throw new BusinessException(ErrorCode.CHAT_NOT_ASSIGNEE,
                        "Only a chat supervisor assigns a conversation; take it yourself instead").localized("refusal.chat.supervisorAssigns");
            }
        } else if (!by.supervisor() && !previous.equals(by.userId())) {
            throw new BusinessException(ErrorCode.CHAT_NOT_ASSIGNEE);
        }
        giveTo(agentId, now);
        if (status == ConversationStatus.NEW || status == ConversationStatus.QUEUED) {
            move(ConversationStatus.ASSIGNED, by, now, null);
        }
        record(previous == null ? ConversationEventType.ASSIGNED : ConversationEventType.TRANSFERRED, by, now, null,
                agentId, note, previous == null ? null : "{\"previousAgent\":\"" + previous + "\"}");
    }

    /**
     * Numbers a message of the customer (16 §4.6 step 18, §5): one waiting on the customer is active again; a resolved
     * or auto-closed one within its reopen window is REOPENED.
     *
     * @return the message's sequence
     * @throws BusinessException {@code CHAT_CONVERSATION_ENDED} for a closed one, or one past its reopen window: the
     *                           customer starts a new conversation that continues it
     */
    public long acceptCustomerMessage(Actor customer, Instant now) {
        return acceptCustomerMessage(customer, now, Due.NONE);
    }

    /**
     * {@link #acceptCustomerMessage(Actor, Instant)}, starting the first-response clock at {@code dueIfNotRunning} when
     * none runs yet: a conversation the system opened for a card waits for nobody until the customer asks something.
     */
    public long acceptCustomerMessage(Actor customer, Instant now, Instant dueIfNotRunning) {
        return acceptCustomerMessage(customer, now, new Due(dueIfNotRunning, null));
    }

    /**
     * {@link #acceptCustomerMessage(Actor, Instant)}, starting each BR-09 clock that does not run yet at what
     * {@code due} says - and the resolution clock again when this message reopens a resolved or auto-closed
     * conversation: what the customer asks now is a new thing to resolve.
     */
    public long acceptCustomerMessage(Actor customer, Instant now, Due due) {
        if (!customer.isCustomer()) {
            throw new IllegalArgumentException("Not the customer");
        }
        boolean reopened = false;
        if (status == ConversationStatus.RESOLVED || status == ConversationStatus.AUTO_CLOSED) {
            if (!reopensAt(now)) {
                throw new BusinessException(ErrorCode.CHAT_CONVERSATION_ENDED);
            }
            move(ConversationStatus.REOPENED, customer, now, "The customer wrote again");
            reopened = true;
        } else if (status == ConversationStatus.CLOSED) {
            throw new BusinessException(ErrorCode.CHAT_CONVERSATION_ENDED);
        } else if (status == ConversationStatus.WAITING_ON_CUSTOMER) {
            move(ConversationStatus.ACTIVE, customer, now, "The customer answered");
        } else if (status == ConversationStatus.WAITING_ON_INTERNAL) {
            // D5 (F5): the customer is talking again, so the agent owes them an answer whatever the colleague says;
            // the open questions stay open and the row shows them. ESCALATED stays: a supervisor owns that state.
            move(ConversationStatus.ACTIVE, customer, now, CUSTOMER_WROTE_NOTE);
        }
        lastCustomerMessageAt = now;
        if (awaitingReplySince == null) {
            awaitingReplySince = now;
        }
        clearSnooze(customer, WAKE_CUSTOMER_WROTE, now);
        if (firstRespondedAt == null && firstResponseDueAt == null && due.firstResponse() != null) {
            firstResponseDueAt = due.firstResponse();
        }
        startResolutionClock(due.resolution(), reopened);
        return next(now);
    }

    /**
     * The customer comes back to a resolved or auto-closed conversation inside its reopen window (16 §5): REOPENED, for
     * the agent to take up again.
     *
     * @throws BusinessException {@code CHAT_CONVERSATION_ENDED} for one that is not, or no longer, reopenable
     */
    public void reopen(Actor customer, Instant now) {
        reopen(customer, now, null);
    }

    /**
     * {@link #reopen(Actor, Instant)}, its resolution due again at {@code resolutionDue} (BR-09): the customer came
     * back because something is not resolved after all.
     */
    public void reopen(Actor customer, Instant now, Instant resolutionDue) {
        if (!customer.isCustomer()) {
            throw new IllegalArgumentException("Not the customer");
        }
        if (!reopensAt(now)) {
            throw new BusinessException(ErrorCode.CHAT_CONVERSATION_ENDED);
        }
        move(ConversationStatus.REOPENED, customer, now, "The customer came back");
        startResolutionClock(resolutionDue, true);
    }

    /**
     * Numbers an agent's message to the customer. Only who {@link #answers} writes to the customer (16 BR-12; 16 edge
     * case "nhiều agent cùng mở": the others watch): the first answer stops the first-response clock (BR-09), an
     * assigned or reopened conversation becomes ACTIVE, and the customer no longer waits for a reply (D12.1).
     *
     * @return the message's sequence
     * @throws BusinessException {@code CHAT_NOT_ASSIGNEE} ({@code refusal.chat.supervisorTakeOver} for a supervisor
     *                           who must take it over first), or {@code CHAT_CONVERSATION_ENDED} for an ended one
     */
    public long acceptAgentMessage(Actor agent, Instant now) {
        requireStaff(agent);
        if (status.isEnded()) {
            throw new BusinessException(ErrorCode.CHAT_CONVERSATION_ENDED);
        }
        requireAnswers(agent);
        if (status == ConversationStatus.ASSIGNED || status == ConversationStatus.REOPENED) {
            move(ConversationStatus.ACTIVE, agent, now, null);
        }
        if (firstRespondedAt == null) {
            firstRespondedAt = now;
            record(ConversationEventType.FIRST_RESPONSE, agent, now, null, null, null, null);
        }
        awaitingReplySince = null;
        return next(now);
    }

    /**
     * A card posted into the conversation (package 3). One a staff member sent (a quote, transfer details) speaks to the
     * customer as a reply does, so the customer no longer waits (D12.1); one the system drew from a document's move does
     * not answer anything they asked. A closed conversation takes none.
     */
    public long acceptCard(Actor sender, Instant now) {
        requireNotClosed();
        if (sender.isStaff()) {
            awaitingReplySince = null;
        }
        return next(now);
    }

    /**
     * Numbers an internal note: any staff member who may see the conversation writes one, at any time (16 §4.6 step 16:
     * colleagues answer the agent here). It moves nothing.
     */
    public long acceptInternalNote(Actor author, Instant now) {
        requireStaff(author);
        return next(now);
    }

    /** Numbers a card or a system line (package 3). A closed conversation takes none. */
    public long acceptSystemMessage(Instant now) {
        requireNotClosed();
        return next(now);
    }

    /**
     * {@link #changeStatus(Actor, ConversationStatus, String, UUID, Instant, Duration, boolean)} naming no supervisor
     * and with no open internal question: every move but escalating and waiting on another team.
     */
    public void changeStatus(Actor by, ConversationStatus target, String reason, Instant now, Duration reopenWindow) {
        changeStatus(by, target, reason, null, now, reopenWindow, false);
    }

    /**
     * The moves of 16 §5 asked for by who {@link #steers} the conversation: waiting on the customer or on another team,
     * escalating (with the reason, 16 §4.6 step 17), resolving (the reopen window starts) and coming back to ACTIVE.
     * Only a supervisor takes an escalated conversation further. NEW, QUEUED, ASSIGNED, REOPENED, AUTO_CLOSED and
     * CLOSED are reached by other methods, never asked for.
     *
     * <ul>
     *   <li>ESCALATED names the supervisor it goes to ({@code escalateTo}, D6): recorded with the time, and named on
     *       the log line. Whether they are an active supervisor is the caller's check.</li>
     *   <li>WAITING_ON_INTERNAL needs an open internal question ({@code hasOpenInternalRequest}, D4): a wait that names
     *       nobody tells nobody (F4). {@code tg_conversation_waiting_on_internal} states it again at commit.</li>
     *   <li>RESOLVED: nobody waits for a reply any more, and the snooze ends.</li>
     * </ul>
     *
     * @throws BusinessException {@code CHAT_TRANSITION_NOT_ALLOWED} for a move 16 §5 does not have from here, or that
     *                           is not asked for; {@code CHAT_NOT_ASSIGNEE}; {@code VALIDATION_FAILED} for an escalation
     *                           without a reason; {@code CHAT_ESCALATION_TARGET_INVALID} for one naming nobody;
     *                           {@code CHAT_INTERNAL_REQUEST_REQUIRED}
     */
    public void changeStatus(Actor by, ConversationStatus target, String reason, UUID escalateTo, Instant now,
                             Duration reopenWindow, boolean hasOpenInternalRequest) {
        requireStaff(by);
        if (!askedForByHand(target)) {
            throw new BusinessException(ErrorCode.CHAT_TRANSITION_NOT_ALLOWED,
                    "A conversation is not moved to " + target + " by hand").localized("refusal.chat.notByHand", target);
        }
        if (!status.canMoveTo(target)) {
            throw new BusinessException(ErrorCode.CHAT_TRANSITION_NOT_ALLOWED,
                    status + " -> " + target + " is not a move of the conversation (16 §5)")
                    .localized("refusal.chat.notAMove", status, target);
        }
        if (status == ConversationStatus.ESCALATED && !by.supervisor()) {
            throw new BusinessException(ErrorCode.CHAT_NOT_ASSIGNEE,
                    "An escalated conversation is the chat supervisor's to take further").localized("refusal.chat.escalatedSupervisor");
        }
        requireSteers(by);
        String why = reason == null || reason.isBlank() ? null : reason.strip();
        if (target == ConversationStatus.ESCALATED) {
            if (why == null) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Say why the conversation is escalated").localized("refusal.chat.escalationReason");
            }
            if (escalateTo == null) {
                throw new BusinessException(ErrorCode.CHAT_ESCALATION_TARGET_INVALID,
                        "Name the chat supervisor the conversation goes to").localized("refusal.chat.escalationTarget");
            }
            escalationReason = why.length() > 1000 ? why.substring(0, 1000) : why;
            escalatedToId = escalateTo;
            escalatedAt = now;
        }
        if (target == ConversationStatus.WAITING_ON_INTERNAL && !hasOpenInternalRequest) {
            throw new BusinessException(ErrorCode.CHAT_INTERNAL_REQUEST_REQUIRED);
        }
        if (target == ConversationStatus.RESOLVED) {
            resolvedAt = now;
            resolvedBy = by.userId();
            reopenUntil = now.plus(reopenWindow);
            awaitingReplySince = null;
            clearSnooze(by, WAKE_ENDED, now);
        }
        // An escalation's log line names whom it went to (D6.1): STATUS_CHANGED's target_user_id.
        move(target, by, now, why, target == ConversationStatus.ESCALATED ? escalateTo : null);
    }

    /**
     * The last open internal question of a conversation waiting on another team was answered or withdrawn (D4): the
     * system brings it back to ACTIVE - the agent has what they waited for, or nothing left to wait for.
     *
     * @return whether it moved
     */
    public boolean internalRequestsClosed(Instant now) {
        if (status != ConversationStatus.WAITING_ON_INTERNAL) {
            return false;
        }
        move(ConversationStatus.ACTIVE, Actor.system(), now, "No internal question is open any more");
        return true;
    }

    /**
     * Sales reopen a resolved or auto-closed conversation themselves inside its reopen window (D9 [OWNER], default
     * adopted; 16 §5 had only the customer reopen): REOPENED, for {@link #resumeAfterReopen} to take on to ACTIVE in a
     * second stored move (the database judges one move at a time). The resolution clock does not start again: Sales
     * reopened it, the customer asked nothing new. One nobody has goes to the person reopening it.
     *
     * @throws BusinessException {@code CHAT_TRANSITION_NOT_ALLOWED} outside the window or from any other status;
     *                           {@code CHAT_NOT_ASSIGNEE} for anyone but its agent or a supervisor
     */
    public void reopenByStaff(Actor by, Instant now) {
        requireStaff(by);
        if (!reopensAt(now)) {
            throw new BusinessException(ErrorCode.CHAT_TRANSITION_NOT_ALLOWED,
                    status + " -> REOPENED is not open now (16 §5)").localized("refusal.chat.notAMove", status,
                    ConversationStatus.REOPENED);
        }
        requireSteers(by);
        if (assignedAgentId == null) {
            giveTo(by.userId(), now);
        }
        move(ConversationStatus.REOPENED, by, now, "Sales reopened the conversation");
    }

    /** The second move of {@link #reopenByStaff}: REOPENED to ACTIVE, by the same person. */
    public void resumeAfterReopen(Actor by, Instant now) {
        requireStatus(ConversationStatus.REOPENED);
        move(ConversationStatus.ACTIVE, by, now, null);
    }

    /**
     * The agent asks to be reminded of the conversation at {@code until} (D8, "Nhắc tôi sau"): only the assigned agent,
     * on their own open conversation, between {@code min} and {@code max} from now. Personal: nothing else changes -
     * the status stays and the SLA clocks run on, the customer's wait is not paused.
     *
     * @throws BusinessException {@code CHAT_SNOOZE_NOT_ALLOWED}; {@code VALIDATION_FAILED}
     *                           ({@code refusal.chat.snoozeWindow}) outside the window
     */
    public void snooze(Actor by, Instant until, Instant now, Duration min, Duration max) {
        requireStaff(by);
        if (!snoozableBy(by)) {
            throw new BusinessException(ErrorCode.CHAT_SNOOZE_NOT_ALLOWED);
        }
        if (until == null || until.isBefore(now.plus(min)) || until.isAfter(now.plus(max))) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Snooze between " + min + " and " + max
                    + " from now").localized("refusal.chat.snoozeWindow");
        }
        snoozedUntil = until;
        snoozedBy = by.userId();
        record(ConversationEventType.SNOOZED, by, now, null, null, null, "{\"until\":\"" + until + "\"}");
    }

    /**
     * The agent cancels their reminder (D8).
     *
     * @throws BusinessException {@code CHAT_SNOOZE_NOT_ALLOWED} for anyone but the agent who snoozed it, or when there is
     *                           no reminder
     */
    public void unsnooze(Actor by, Instant now) {
        requireStaff(by);
        if (snoozedUntil == null || !by.userId().equals(snoozedBy)) {
            throw new BusinessException(ErrorCode.CHAT_SNOOZE_NOT_ALLOWED);
        }
        clearSnooze(by, WAKE_BY_AGENT, now);
    }

    /**
     * The reminder is due (the wake job, D8): cleared and logged.
     *
     * @return the time it was set for (it names the bell, B9), or null when there is nothing to wake now
     */
    public Instant wakeIfDue(Instant now) {
        if (snoozedUntil == null || snoozedUntil.isAfter(now)) {
            return null;
        }
        Instant due = snoozedUntil;
        clearSnooze(Actor.system(), WAKE_DUE, now);
        return due;
    }

    /** Whether {@code by} may snooze it now: its own assigned agent, on an open conversation with an agent (D8). */
    public boolean snoozableBy(Actor by) {
        return by.isStaff() && assignedAgentId != null && assignedAgentId.equals(by.userId()) && !status.isEnded()
                && status != ConversationStatus.NEW && status != ConversationStatus.QUEUED;
    }

    /** What the target of a merge takes from this conversation (D7 step 6): read before {@link #mergeInto}. */
    public MergeFacts mergeFacts() {
        return new MergeFacts(awaitingReplySince, resolutionDueAt);
    }

    /**
     * Merges this conversation into {@code target} (D7): both open, of the same customer, neither merged, not itself;
     * {@code by} steers both - a supervisor, or the same assigned agent on both. This one closes for good, naming the
     * target, when and who; its messages stay where they are (a message never changes conversation), its snooze ends
     * and nobody waits on it any more - the target carries the wait ({@link #absorb}). Irreversible (D7 [OWNER] O6).
     * The database states the rule again ({@code check_conversation_lifecycle}, {@code ck_conversation_merge}).
     *
     * @throws BusinessException {@code CHAT_MERGE_NOT_ALLOWED}, localized by reason
     */
    public void mergeInto(Actor by, Conversation target, String detailJson, Instant now) {
        requireStaff(by);
        String refused = mergeRefusal(by, target);
        if (refused != null) {
            throw new BusinessException(ErrorCode.CHAT_MERGE_NOT_ALLOWED, "Not merged: " + refused)
                    .localized("refusal.chat." + refused);
        }
        clearSnooze(by, WAKE_MERGED, now);
        awaitingReplySince = null;
        mergedIntoId = target.id();
        mergedAt = now;
        mergedBy = by.userId();
        closedAt = now;
        ConversationStatus from = status;
        status = ConversationStatus.CLOSED;
        statusChangedAt = now;
        log.add(new LogEntry(Identifiers.newId(), id, ConversationEventType.STATUS_CHANGED, by.type(), by.userId(), now,
                from, ConversationStatus.CLOSED, null, null, null, "Merged into another conversation", null));
        record(ConversationEventType.MERGED, by, now, null, null, null, detailJson);
    }

    /**
     * Why {@code by} may not merge this conversation into {@code target} - the key of its localized refusal
     * ({@code mergeSelf}, {@code mergeOtherCustomer}, {@code mergeOtherProject}, {@code mergeEnded},
     * {@code mergeAlreadyMerged}, {@code mergeNotInCharge}) - or null when they may.
     */
    public String mergeRefusal(Actor by, Conversation target) {
        if (target == null || target.id().equals(id)) {
            return "mergeSelf";
        }
        if (!target.customerId().equals(customerId)) {
            return "mergeOtherCustomer";
        }
        // One conversation per project (owner decision Q8): merging across projects would put one project's quote
        // or contract cards in another project's thread, the mix-up the per-project conversation exists to end.
        if (!java.util.Objects.equals(projectId, target.projectId())) {
            return "mergeOtherProject";
        }
        if (mergedIntoId != null || target.mergedIntoId() != null) {
            return "mergeAlreadyMerged";
        }
        if (status.isEnded() || target.status().isEnded()) {
            return "mergeEnded";
        }
        boolean sameAgent = assignedAgentId != null && assignedAgentId.equals(by.userId())
                && assignedAgentId.equals(target.assignedAgentId());
        if (!by.isStaff() || !(by.supervisor() || sameAgent)) {
            return "mergeNotInCharge";
        }
        return null;
    }

    /**
     * The target of a merge takes the source's wait (D7 step 6-7): the earlier "awaiting reply since" and resolution
     * due time; a source whose customer waited for an answer brings a target waiting on the customer back to ACTIVE;
     * its own snooze ends. Logged MERGED with {@code detailJson}.
     */
    public void absorb(Actor by, MergeFacts source, String detailJson, Instant now) {
        if (source.awaitingReplySince() != null && (awaitingReplySince == null
                || source.awaitingReplySince().isBefore(awaitingReplySince))) {
            awaitingReplySince = source.awaitingReplySince();
        }
        if (source.resolutionDueAt() != null && (resolutionDueAt == null
                || source.resolutionDueAt().isBefore(resolutionDueAt))) {
            resolutionDueAt = source.resolutionDueAt();
        }
        if (source.awaitingReplySince() != null && status == ConversationStatus.WAITING_ON_CUSTOMER) {
            move(ConversationStatus.ACTIVE, Actor.system(), now, "A merged conversation's customer waits for an answer");
        }
        clearSnooze(by, WAKE_MERGED, now);
        record(ConversationEventType.MERGED, by, now, null, null, null, detailJson);
    }

    /**
     * Whom the conversation waits on now, since when, and who that is (D12.1) - pure: the oldest open internal
     * question's time and the person asked are the caller's to give.
     *
     * <p>This is the one definition of how long a conversation has waited: the badge reads it, and the inbox's
     * longest-wait order ({@code InboxFilter.Sort.WAITING_LONGEST}) is the same rule in SQL
     * ({@code ConversationRepositoryAdapter.WAITING_SINCE}), so the row that says it waited longest is the first one
     * (flow audit 2026-12-03 round 3, G6: the order read {@code awaiting_reply_since} alone, and a conversation nobody
     * had claimed - waiting longest of all - came last). Waiting on the customer, or on nobody, it has no place in that
     * order. An unclaimed conversation waits since it came to the queue - or, put back in it, since the customer's
     * unanswered message if that is older: the customer has waited since then, whoever held it meanwhile.</p>
     */
    public Waiting waitingOn(Instant oldestOpenRequestAt, UUID oldestOpenRequestAssignee) {
        return switch (status) {
            case NEW, QUEUED -> new Waiting(WaitingOn.SALES_CLAIM, unclaimedSince(), null);
            case ESCALATED -> new Waiting(WaitingOn.SUPERVISOR, escalatedAt != null ? escalatedAt : statusChangedAt,
                    escalatedToId);
            case WAITING_ON_INTERNAL -> new Waiting(WaitingOn.INTERNAL,
                    oldestOpenRequestAt != null ? oldestOpenRequestAt : statusChangedAt, oldestOpenRequestAssignee);
            case WAITING_ON_CUSTOMER -> new Waiting(WaitingOn.CUSTOMER, statusChangedAt, null);
            case ASSIGNED, REOPENED -> new Waiting(WaitingOn.SALES,
                    awaitingReplySince != null ? awaitingReplySince : statusChangedAt, assignedAgentId);
            case ACTIVE -> awaitingReplySince == null ? Waiting.NONE
                    : new Waiting(WaitingOn.SALES, awaitingReplySince, assignedAgentId);
            case RESOLVED, AUTO_CLOSED, CLOSED -> Waiting.NONE;
        };
    }

    /** The earlier of the customer's unanswered message and the moment it came to the queue (requeued, or opened). */
    private Instant unclaimedSince() {
        Instant queued = requeuedAt != null ? requeuedAt : createdAt;
        return awaitingReplySince != null && (queued == null || awaitingReplySince.isBefore(queued))
                ? awaitingReplySince : queued;
    }

    /**
     * The customer stayed silent past the waiting time (package 3's job): AUTO_CLOSED, reopenable like a resolved
     * conversation until {@code reopenWindow} from now.
     */
    public void autoClose(Instant now, Duration reopenWindow) {
        requireStatus(ConversationStatus.WAITING_ON_CUSTOMER);
        awaitingReplySince = null;
        clearSnooze(Actor.system(), WAKE_ENDED, now);
        autoClosedAt = now;
        reopenUntil = now.plus(reopenWindow);
        move(ConversationStatus.AUTO_CLOSED, Actor.system(), now, "The customer did not answer");
    }

    /** The reopen window passed (package 3's job): CLOSED for good. */
    public void close(Instant now) {
        if (status != ConversationStatus.RESOLVED && status != ConversationStatus.AUTO_CLOSED) {
            throw new BusinessException(ErrorCode.CHAT_TRANSITION_NOT_ALLOWED, status + " -> CLOSED (16 §5)");
        }
        if (reopensAt(now)) {
            throw new BusinessException(ErrorCode.CHAT_TRANSITION_NOT_ALLOWED, "The reopen window is still open").localized("refusal.chat.reopenWindowOpen");
        }
        closedAt = now;
        move(ConversationStatus.CLOSED, Actor.system(), now, null);
    }

    /** Logs that a context was attached (by the opener, an agent, or the system for a card). */
    public void contextAttached(Actor by, UUID contextId, Instant now) {
        record(ConversationEventType.CONTEXT_ATTACHED, by, now, contextId, null, null, null);
    }

    /** Logs a consequential action on a message (a note written, a card sent or acted on...). */
    public void logMessageAction(ConversationEventType type, Actor by, UUID messageId, UUID contextId, String note,
                                 String detailJson, Instant now) {
        LogEntry entry = new LogEntry(Identifiers.newId(), id, type, by.type(), by.userId(), now, null, null,
                contextId, messageId, null, note, detailJson);
        log.add(entry);
    }

    /** Whether the customer's word at {@code now} still reopens it: resolved or auto-closed, inside the window. */
    public boolean reopensAt(Instant now) {
        return (status == ConversationStatus.RESOLVED || status == ConversationStatus.AUTO_CLOSED)
                && reopenUntil != null && now.isBefore(reopenUntil);
    }

    /**
     * Whether a customer reopening it gets a new conversation rather than this one: closed, or ended past its window.
     */
    public boolean continuesAsNewAt(Instant now) {
        return status == ConversationStatus.CLOSED || (status.isEnded() && !reopensAt(now));
    }

    /**
     * The first answer is late and the supervisors have not been told yet (BR-09, the SLA job): marks them told and
     * logs FIRST_RESPONSE_OVERDUE, once - the job runs every minute, the alert goes out once per conversation.
     *
     * @return whether they are to be told now
     */
    public boolean alertFirstResponseOverdue(Instant now) {
        if (!firstResponseOverdueAt(now) || firstResponseAlertedAt != null) {
            return false;
        }
        firstResponseAlertedAt = now;
        record(ConversationEventType.FIRST_RESPONSE_OVERDUE, Actor.system(), now, null, assignedAgentId, null,
                "{\"dueAt\":\"" + firstResponseDueAt + "\"}");
        return true;
    }

    /**
     * The conversation is not resolved by its resolution target and the supervisors have not been told yet (BR-09, the
     * SLA job): marks them told and logs RESOLUTION_OVERDUE, once per run of the clock - a reopened conversation's new
     * clock may alert again.
     *
     * @return whether they are to be told now
     */
    public boolean alertResolutionOverdue(Instant now) {
        if (!resolutionOverdueAt(now) || resolutionAlertedAt != null) {
            return false;
        }
        resolutionAlertedAt = now;
        record(ConversationEventType.RESOLUTION_OVERDUE, Actor.system(), now, null, assignedAgentId, null,
                "{\"dueAt\":\"" + resolutionDueAt + "\"}");
        return true;
    }

    /** Whether the resolution is late: the conversation goes on and was to be resolved before {@code now} (BR-09). */
    public boolean resolutionOverdueAt(Instant now) {
        return resolutionDueAt != null && !status.isEnded() && resolutionDueAt.isBefore(now);
    }

    /**
     * The customer rates how the conversation went (16 §4.6 step 18, BR-09 CSAT; decided 2026-11-13: 1 to 5 stars and an
     * optional comment), once, while it is resolved: a rating asked of a conversation still going on would rate half of
     * it, and a second rating would let one conversation count twice.
     *
     * @throws BusinessException {@code CHAT_CSAT_NOT_OPEN} unless it is resolved; {@code CHAT_CSAT_ALREADY_GIVEN};
     *                           {@code VALIDATION_FAILED} for a score outside 1-5
     */
    public void rate(Actor customer, int score, String comment, Instant now) {
        if (!customer.isCustomer()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Only the customer rates the conversation").localized("refusal.chat.customerRates");
        }
        if (csatSubmittedAt != null) {
            throw new BusinessException(ErrorCode.CHAT_CSAT_ALREADY_GIVEN);
        }
        if (status != ConversationStatus.RESOLVED) {
            throw new BusinessException(ErrorCode.CHAT_CSAT_NOT_OPEN);
        }
        if (score < 1 || score > 5) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A rating is 1 to 5 stars").localized("refusal.chat.ratingRange");
        }
        String said = comment == null || comment.isBlank() ? null : SensitiveData.mask(comment.strip());
        if (said != null && said.length() > MAX_CSAT_COMMENT) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "A comment is at most " + MAX_CSAT_COMMENT + " characters").localized("refusal.chat.commentTooLong", MAX_CSAT_COMMENT);
        }
        csatScore = score;
        csatComment = said;
        csatSubmittedAt = now;
        record(ConversationEventType.CSAT_SUBMITTED, customer, now, null, null, null, "{\"score\":" + score + "}");
    }

    /**
     * Whether {@code agent} may act for the conversation towards the customer - draw up a quote from its card, send
     * transfer details: the same rule as answering ({@link #acceptAgentMessage}), who {@link #answers} (D6.3).
     *
     * @throws BusinessException {@code CHAT_NOT_ASSIGNEE}; {@code CHAT_CONVERSATION_ENDED} for a closed one
     */
    public void requireInCharge(Actor agent, boolean evenIfEnded) {
        requireStaff(agent);
        if (status == ConversationStatus.CLOSED || (!evenIfEnded && status.isEnded())) {
            throw new BusinessException(ErrorCode.CHAT_CONVERSATION_ENDED);
        }
        requireAnswers(agent);
    }

    /**
     * Whether {@code agent} may act for the conversation towards the customer now - answer it, send transfer details,
     * act on a card: what {@link #acceptAgentMessage} and {@link #requireInCharge(Actor, boolean)} (not even if ended)
     * accept. Asked by the views so a client never offers what these would refuse with {@code CHAT_NOT_ASSIGNEE}.
     */
    public boolean answerableBy(Actor agent) {
        return agent.isStaff() && !status.isEnded() && answers(agent);
    }

    /**
     * Whether a supervisor who may not answer it could take it over and answer then (D6.3 "Tiếp quản": the existing
     * assignment to themselves): a supervisor, not its agent, on an open conversation someone else answers.
     */
    public boolean takeOverOpenTo(Actor agent) {
        return agent.isStaff() && agent.supervisor() && !status.isEnded() && assignedAgentId != null
                && !assignedAgentId.equals(agent.userId()) && !answers(agent);
    }

    /**
     * Who writes to the customer (D6.3 [OWNER] O5, 16 BR-12): the assigned agent; a supervisor only on a conversation
     * escalated to them (or to nobody: a row from before escalations named someone) or on one with no agent. Any other
     * supervisor takes it over first.
     */
    public boolean answers(Actor agent) {
        if (!agent.isStaff()) {
            return false;
        }
        if (assignedAgentId != null && assignedAgentId.equals(agent.userId())) {
            return true;
        }
        if (!agent.supervisor()) {
            return false;
        }
        return assignedAgentId == null || (status == ConversationStatus.ESCALATED
                && (escalatedToId == null || escalatedToId.equals(agent.userId())));
    }

    /**
     * Who moves the conversation along (D6.3): the assigned agent or any chat supervisor - status moves, hand-overs,
     * merges, internal questions, attaching documents.
     */
    public boolean steers(Actor agent) {
        return agent.isStaff() && (agent.supervisor()
                || (assignedAgentId != null && assignedAgentId.equals(agent.userId())));
    }

    /** Whether {@code agent} may take the conversation now: what {@link #claim} accepts. */
    public boolean claimableBy(Actor agent) {
        return agent.isStaff() && status != ConversationStatus.CLOSED && assignedAgentId == null;
    }

    /**
     * Whether {@code by} may hand the conversation to someone: what {@link #handTo} accepts of the person asking - a
     * supervisor always, the agent in charge their own. Whom it goes to is checked when they ask.
     */
    public boolean assignableBy(Actor by) {
        return by.isStaff() && status != ConversationStatus.CLOSED && steers(by);
    }

    /**
     * The statuses {@code by} may ask for from here ({@link #changeStatus}): the moves of 16 §5 that are asked for by
     * hand, and none unless they are in charge - an escalated conversation only for a supervisor. Empty for anyone
     * else, so the views offer exactly what {@code changeStatus} accepts.
     */
    public Set<ConversationStatus> movesOpenTo(Actor by) {
        if (!by.isStaff() || (status == ConversationStatus.ESCALATED && !by.supervisor()) || !steers(by)) {
            return Set.of();
        }
        Set<ConversationStatus> open = EnumSet.noneOf(ConversationStatus.class);
        for (ConversationStatus target : status.next()) {
            if (askedForByHand(target)) {
                open.add(target);
            }
        }
        return Set.copyOf(open);
    }

    /** Whether the first answer is late: none came, and it was due before {@code now} (BR-09). */
    public boolean firstResponseOverdueAt(Instant now) {
        return firstRespondedAt == null && firstResponseDueAt != null && !status.isEnded()
                && firstResponseDueAt.isBefore(now);
    }

    /** The log lines written since the last save, in order, for the repository to append. */
    public List<LogEntry> pullLog() {
        List<LogEntry> copy = List.copyOf(log);
        log.clear();
        return copy;
    }

    public Snapshot snapshot() {
        return new Snapshot(id, customerId, orderId, subject, status, openedByType, openedBy, assignedAgentId,
                assignedAt, statusChangedAt, firstResponseDueAt, firstRespondedAt, firstResponseAlertedAt,
                resolutionDueAt, resolutionAlertedAt, escalationReason, escalatedToId, resolvedAt, resolvedBy,
                autoClosedAt, closedAt, reopenUntil, lastCustomerMessageAt, lastMessageAt, lastMessageSeq, csatScore,
                csatComment, csatSubmittedAt, continuedFromId, mergedIntoId, requeuedAt, projectId, awaitingReplySince,
                escalatedAt, snoozedUntil, snoozedBy, mergedAt, mergedBy, createdAt, modifiedAt, version);
    }

    private void move(ConversationStatus target, Actor by, Instant now, String note) {
        move(target, by, now, note, null);
    }

    private void move(ConversationStatus target, Actor by, Instant now, String note, UUID targetUser) {
        if (!status.canMoveTo(target)) {
            throw new BusinessException(ErrorCode.CHAT_TRANSITION_NOT_ALLOWED,
                    status + " -> " + target + " is not a move of the conversation (16 §5)")
                    .localized("refusal.chat.notAMove", status, target);
        }
        ConversationStatus from = status;
        status = target;
        statusChangedAt = now;
        log.add(new LogEntry(Identifiers.newId(), id, ConversationEventType.STATUS_CHANGED, by.type(), by.userId(), now,
                from, target, null, null, targetUser, note, null));
    }

    private void record(ConversationEventType type, Actor by, Instant now, UUID contextId, UUID target, String note,
                        String detailJson) {
        log.add(new LogEntry(Identifiers.newId(), id, type, by.type(), by.userId(), now, null, null, contextId, null,
                target, note, detailJson));
    }

    /**
     * Starts the resolution clock at {@code due} unless one runs already; {@code again} restarts it, the earlier alert
     * forgotten with it. A null {@code due} starts nothing.
     */
    private void startResolutionClock(Instant due, boolean again) {
        if (due != null && (resolutionDueAt == null || again)) {
            resolutionDueAt = due;
            resolutionAlertedAt = null;
        }
    }

    /**
     * Someone has the conversation now: the queue's flag (BR-S08) means nothing any more, and the previous agent's
     * snooze (D8: the agent's own reminder) goes with them.
     */
    private void giveTo(UUID agentId, Instant now) {
        if (!agentId.equals(assignedAgentId)) {
            clearSnooze(Actor.system(), WAKE_HANDED_OVER, now);
        }
        assignedAgentId = agentId;
        assignedAt = now;
        requeuedAt = null;
    }

    private long next(Instant now) {
        lastMessageSeq++;
        lastMessageAt = now;
        return lastMessageSeq;
    }

    private void requireAnswers(Actor agent) {
        if (!answers(agent)) {
            if (steers(agent)) {
                throw new BusinessException(ErrorCode.CHAT_NOT_ASSIGNEE,
                        "Take the conversation over before answering the customer (16 BR-12)")
                        .localized("refusal.chat.supervisorTakeOver");
            }
            throw new BusinessException(ErrorCode.CHAT_NOT_ASSIGNEE);
        }
    }

    private void requireSteers(Actor agent) {
        if (!steers(agent)) {
            throw new BusinessException(ErrorCode.CHAT_NOT_ASSIGNEE);
        }
    }

    /** Ends the snooze, if there is one, logging why (D8). */
    private void clearSnooze(Actor by, String reason, Instant now) {
        if (snoozedUntil == null) {
            return;
        }
        String until = snoozedUntil.toString();
        snoozedUntil = null;
        snoozedBy = null;
        record(ConversationEventType.UNSNOOZED, by, now, null, null, null,
                "{\"reason\":\"" + reason + "\",\"until\":\"" + until + "\"}");
    }

    /** NEW, QUEUED, ASSIGNED, REOPENED, AUTO_CLOSED and CLOSED are reached by other methods, never asked for. */
    private static boolean askedForByHand(ConversationStatus target) {
        return target != null && !target.isInitial() && target != ConversationStatus.REOPENED
                && target != ConversationStatus.AUTO_CLOSED && target != ConversationStatus.CLOSED;
    }

    private void requireStaff(Actor actor) {
        if (!actor.isStaff()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "This is the staff's to do").localized("refusal.chat.staffAction");
        }
    }

    private void requireNotClosed() {
        if (status == ConversationStatus.CLOSED) {
            throw new BusinessException(ErrorCode.CHAT_CONVERSATION_ENDED);
        }
    }

    private void requireStatus(ConversationStatus expected) {
        if (status != expected) {
            throw new BusinessException(ErrorCode.CHAT_TRANSITION_NOT_ALLOWED,
                    "Expected a " + expected + " conversation, it is " + status).localized("refusal.chat.expectedStatus", expected, status);
        }
    }

    public Instant lastCustomerMessageAt() { return lastCustomerMessageAt; }
    public Instant statusChangedAt() { return statusChangedAt; }
    public Instant firstResponseAlertedAt() { return firstResponseAlertedAt; }
    public Instant resolvedAt() { return resolvedAt; }
    public Integer csatScore() { return csatScore; }
    public String csatComment() { return csatComment; }
    public Instant csatSubmittedAt() { return csatSubmittedAt; }
    public SenderType openedByType() { return openedByType; }
    public UUID id() { return id; }
    public UUID customerId() { return customerId; }
    public UUID orderId() { return orderId; }
    public String subject() { return subject; }
    public ConversationStatus status() { return status; }
    public UUID assignedAgentId() { return assignedAgentId; }
    public Instant firstResponseDueAt() { return firstResponseDueAt; }
    public Instant resolutionDueAt() { return resolutionDueAt; }
    public Instant resolutionAlertedAt() { return resolutionAlertedAt; }
    public Instant firstRespondedAt() { return firstRespondedAt; }
    public Instant reopenUntil() { return reopenUntil; }
    public long lastMessageSeq() { return lastMessageSeq; }
    public Instant lastMessageAt() { return lastMessageAt; }
    public UUID continuedFromId() { return continuedFromId; }
    /** When it went back to the queue because its agent's account stopped working (BR-S08); null otherwise. */
    public Instant requeuedAt() { return requeuedAt; }
    public Instant createdAt() { return createdAt; }
    /**
     * When the row last changed, falling back to when it was created: the sort key of the staff queue
     * ({@code coalesce(last_modified_at, created_at)}, owner decision SORT-COL-0303), so a client that is told of a
     * change can put the conversation where the server's list puts it.
     */
    public Instant modifiedOrCreatedAt() { return modifiedAt != null ? modifiedAt : createdAt; }
    /** Takes the stamp the store gave the row when it saved it (the aggregate itself never sets it). */
    public void stamped(Instant modifiedAt) {
        if (modifiedAt != null) {
            this.modifiedAt = modifiedAt;
        }
    }
    public long version() { return version; }
    /** The customer's general conversation, of no project (design §7.0); never changes. */
    public boolean general() { return projectId == null; }
    /** The design project it is the conversation of (design §7.0); null for the general one. Never changes. */
    public UUID projectId() { return projectId; }
    /** The first unanswered customer message (D12.1); null when nobody waits for a reply. */
    public Instant awaitingReplySince() { return awaitingReplySince; }
    /** The supervisor it was escalated to (D6); null when none was named. */
    public UUID escalatedToId() { return escalatedToId; }
    public Instant escalatedAt() { return escalatedAt; }
    public String escalationReason() { return escalationReason; }
    /** The agent's reminder (D8); null when none. */
    public Instant snoozedUntil() { return snoozedUntil; }
    public UUID snoozedBy() { return snoozedBy; }
    /** The conversation it was merged into (D7); null unless merged. */
    public UUID mergedIntoId() { return mergedIntoId; }
    public Instant mergedAt() { return mergedAt; }
    public UUID mergedBy() { return mergedBy; }
}
