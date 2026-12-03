package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.ContextKind;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationContext;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.chat.internal.domain.ConversationStatus;
import com.stockflow.chat.internal.domain.ReadMarkers;
import com.stockflow.chat.internal.domain.SenderType;
import com.stockflow.chat.internal.domain.Visibility;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongFunction;
import java.util.function.ToLongFunction;

/**
 * The steps every write to a conversation shares, so each use case states only what is its own: open a conversation
 * (contexts, routing, log), post a message into a locked one (the retry check, numbering, storing, the log, the
 * sender's read marker, the pushes), save a change and tell the clients.
 *
 * <p>Called inside the use case's transaction, never on its own. The order of the stores matters and is kept here:
 * the conversation, then the message, then the log - a log line names the message, and the database checks it exists.
 * </p>
 *
 * <p>Telling the staff ({@link #changed}) keeps to who may read (role screens §C-C, QUYET-DINH A5): the queue topic,
 * which every staff member follows, is told only that the conversation changed; the full row goes to the user queues of
 * the people who read it as theirs ({@link ChatAccess#rowRecipients}), worked out <i>after</i> the change committed,
 * from the conversation and the ownership as they are then (review finding T-3): worked out inside the transaction, an
 * owner change committing just before ours would still have the row pushed to the former owner. And when a change can
 * take the conversation away from someone following it - it changed hands, or it ended - its live subscriptions are
 * judged again after the commit ({@link SocketRevocations#afterCommit}).</p>
 *
 * <p>Telling people outside the conversation (CHAT-HOP-DONG D10): whoever a conversation is given to - at its opening,
 * or when its agent changed in a save, whoever made the change unless it was them - and the agent whose customer
 * wrote, are told on the bell by {@link ChatStaffNotices}, in this transaction.</p>
 */
@Component
public class ConversationWriter {

    /** A message stored, or the earlier attempt of a retried send ({@code replayed}). */
    public record Posted(ChatMessage message, boolean replayed) {
    }

    private final ConversationRepository conversations;
    private final ChatMessageRepository messages;
    private final ReadMarkers markers;
    private final ConversationRouter router;
    private final ChatBroadcaster broadcaster;
    private final ChatViews views;
    private final CustomerService customers;
    private final ChatProperties properties;
    private final ChatNotifier notifier;
    private final SalesOwnerNotices ownerNotices;
    private final AgentDirectory agents;
    private final ChatAccess access;
    private final SocketRevocations revocations;
    private final ChatStaffNotices staffNotices;
    private final Clock clock;

    public ConversationWriter(ConversationRepository conversations, ChatMessageRepository messages,
                              ReadMarkers markers, ConversationRouter router, ChatBroadcaster broadcaster,
                              ChatViews views, CustomerService customers, ChatProperties properties,
                              ChatNotifier notifier, SalesOwnerNotices ownerNotices, AgentDirectory agents,
                              ChatAccess access, SocketRevocations revocations, ChatStaffNotices staffNotices,
                              Clock clock) {
        this.staffNotices = staffNotices;
        this.agents = agents;
        this.access = access;
        this.revocations = revocations;
        this.notifier = notifier;
        this.ownerNotices = ownerNotices;
        this.conversations = conversations;
        this.messages = messages;
        this.markers = markers;
        this.router = router;
        this.broadcaster = broadcaster;
        this.views = views;
        this.customers = customers;
        this.properties = properties;
        this.clock = clock;
    }

    public Instant now() {
        return clock.instant();
    }

    /**
     * When a first answer asked for at {@code from} is due: {@link ChatProperties#firstResponseTarget} of business time
     * later (16 §4.1 step 3, BR-09) - asked on Saturday evening, it is due on Monday morning.
     */
    public Instant firstResponseDue(Instant from) {
        return properties.businessHours().plus(from, properties.firstResponseTarget());
    }

    /**
     * When a conversation asked about at {@code from} is to be resolved: {@link ChatProperties#resolutionTarget}
     * working days later (BR-09) - asked on Saturday at 17:00, by Tuesday at 17:00.
     */
    public Instant resolutionDue(Instant from) {
        return properties.businessHours().plusWorkingDays(from, properties.resolutionTarget().getDays());
    }

    /** Both BR-09 clocks of a customer asking at {@code from}. */
    public Conversation.Due due(Instant from) {
        return new Conversation.Due(firstResponseDue(from), resolutionDue(from));
    }

    /** The conversation under its row lock; {@code CHAT_CONVERSATION_NOT_FOUND} when there is none. */
    public Conversation lock(UUID conversationId) {
        return conversations.findByIdForUpdate(conversationId)
                .orElseThrow(() -> new BusinessException(ErrorCode.CHAT_CONVERSATION_NOT_FOUND));
    }

    /** The customer's conversation under its row lock: another customer's answers the same 404 as none. */
    public Conversation lockOwn(UUID conversationId, UUID customerId) {
        Conversation c = lock(conversationId);
        if (!c.customerId().equals(customerId)) {
            throw new BusinessException(ErrorCode.CHAT_CONVERSATION_NOT_FOUND);
        }
        return c;
    }

    /**
     * Opens a conversation of {@code customerId} about {@code about} (the primary first, already checked against the
     * customer, BR-02), routes it, and logs both. One the customer opens that waits in the queue - nobody looks after
     * them today - is told to the chat supervisors (16 §4.1 step 2, BR-13); one routed to an agent is told to them
     * unless they opened it (D10 B1). Opened about no document, it is a general conversation for good (D3).
     *
     * @param assignTo        the agent it goes to straight away (Sales opening it themselves); null to route it
     * @param continuedFromId the ended conversation it continues; null for a fresh one
     */
    public Conversation open(UUID customerId, String subject, Actor opener, List<ContextResolver.Resolved> about,
                             UUID assignTo, UUID continuedFromId) {
        return open(customerId, subject, opener, about, assignTo, continuedFromId, true);
    }

    /**
     * {@link #open(UUID, String, Actor, List, UUID, UUID)}, with the BR-09 clocks (first response, resolution)
     * running from now ({@code clockRunning}) or from the customer's first word: a conversation the system opens to
     * carry a card that asks Sales nothing (an invoice, a parcel shipped) is not late for an answer nobody asked for.
     */
    public Conversation open(UUID customerId, String subject, Actor opener, List<ContextResolver.Resolved> about,
                             UUID assignTo, UUID continuedFromId, boolean clockRunning) {
        Instant now = clock.instant();
        UUID orderId = about.isEmpty() || about.get(0).ref().kind() != ContextKind.ORDER ? null
                : about.get(0).ref().id();
        Conversation.Due due = clockRunning ? due(now) : Conversation.Due.NONE;
        Conversation c = Conversation.open(Identifiers.newId(), customerId, subject, orderId, opener, continuedFromId,
                now, due, about.isEmpty());
        c.route(assignTo != null ? assignTo : router.agentFor(c).orElse(null), now);
        conversations.save(c);
        for (int i = 0; i < about.size(); i++) {
            ConversationContext attached = conversations.attach(new ConversationContext(Identifiers.newId(), c.id(),
                    about.get(i).ref(), i == 0, opener.userId(), now));
            c.contextAttached(opener, attached.id(), now);
        }
        conversations.append(c.pullLog());
        changed(c, null);
        if (c.status() == ConversationStatus.QUEUED && opener.isCustomer()) {
            ownerNotices.queued(c);
        }
        staffNotices.given(c, opener.userId());
        return c;
    }

    /**
     * Posts a message into {@code c}, which the caller locked and checked the caller may write to.
     *
     * <p>A retried send - the same client id, by the same person, saying the same - answers with the message the first
     * attempt stored and changes nothing; the same client id for anything else is {@code CHAT_CLIENT_MESSAGE_ID_REUSED}
     * and says nothing about the earlier message, which may be someone else's.</p>
     *
     * @param accept numbers the message on the conversation (and applies what the message does to its state)
     * @param build  the message, given its number
     */
    public Posted post(Conversation c, Actor sender, String clientMessageId, String text,
                       ToLongFunction<Conversation> accept, LongFunction<ChatMessage> build) {
        String clientId = clientMessageId == null || clientMessageId.isBlank() ? null : clientMessageId.strip();
        Optional<ChatMessage> earlier = messages.findByClientMessageId(c.id(), clientId);
        if (earlier.isPresent()) {
            ChatMessage first = earlier.get();
            if (Objects.equals(first.senderId(), sender.userId()) && first.senderType() == sender.type()
                    && first.sameText(text)) {
                return new Posted(first, true);
            }
            throw new BusinessException(ErrorCode.CHAT_CLIENT_MESSAGE_ID_REUSED);
        }
        ConversationStatus before = c.status();
        UUID agentBefore = c.assignedAgentId();
        long seq = accept.applyAsLong(c);
        ChatMessage message = build.apply(seq);
        conversations.save(c);
        ChatMessage stored = messages.save(message);
        conversations.append(c.pullLog());
        if (before.isEnded()) {
            rerouteReopened(c);
        }
        if (sender.type() != SenderType.SYSTEM) {
            markers.advance(c.id(), sender.userId(), sender.type(), seq, stored.sentAt());
        }
        List<UUID> customerAccounts = customerAccounts(c);
        broadcaster.message(ChatEvent.MESSAGE_CREATED, views.message(stored), customerAccounts);
        if (sender.isStaff() && stored.visibility() == Visibility.CUSTOMER) {
            notifier.salesReplied(c, customerAccounts, stored.sentAt());
        }
        if (sender.isCustomer()) {
            staffNotices.customerWrote(c, stored.sentAt());
        }
        if (before != c.status() || !Objects.equals(agentBefore, c.assignedAgentId())) {
            changed(c, agentBefore);
        } else {
            tellStaff(c, clock.instant());
        }
        return new Posted(stored, false);
    }

    /**
     * A conversation the customer has just reopened, stored as REOPENED, goes to whoever looks after the customer now
     * ({@link Conversation#rerouteOnReopen}): the router's answer for a new conversation, and whether the agent it kept
     * still answers customers. Stored in a second write, so the database judges RESOLVED to REOPENED, then REOPENED to
     * QUEUED. A reopened conversation sent to the queue is told to the supervisors, as a new one is.
     *
     * @return whether it changed hands (the caller tells the clients)
     */
    public boolean rerouteReopened(Conversation c) {
        if (c.status() != ConversationStatus.REOPENED) {
            return false;
        }
        UUID agent = c.assignedAgentId();
        UUID acting = router.agentFor(c).orElse(null);
        boolean answers = agent == null || agent.equals(acting) || agents.answersCustomers(agent);
        if (!c.rerouteOnReopen(acting, answers, clock.instant())) {
            return false;
        }
        conversations.save(c);
        conversations.append(c.pullLog());
        if (c.status() == ConversationStatus.QUEUED) {
            ownerNotices.queued(c);
        }
        return true;
    }

    /** Saves a change of the conversation that posted no message (a claim, an assignment, a status), and tells. */
    public void save(Conversation c, UUID agentBefore) {
        save(c, agentBefore, null);
    }

    /**
     * {@link #save(Conversation, UUID)} of a change {@code by} made (null: the system): when it gave the conversation
     * to someone else than {@code by}, they hear of it on the bell (D10 B1).
     */
    public void save(Conversation c, UUID agentBefore, UUID by) {
        persist(c);
        changed(c, agentBefore, by);
    }

    /**
     * Stores the conversation and its log lines without telling anyone: one stored move of several the database judges
     * one at a time (ASSIGNED to ACTIVE before WAITING_ON_INTERNAL, RESOLVED to REOPENED before ACTIVE); the last
     * one is {@link #save}d.
     */
    public void persist(Conversation c) {
        conversations.save(c);
        conversations.append(c.pullLog());
    }

    /**
     * Tells the clients the conversation changed: both sides on its topic (the customer's view of it, with nothing
     * staff-only), the staff queue that something changed, and its full staff row to the people who read it as theirs.
     * When it changed hands or is ended, someone following its topics may have stopped reading it: those subscriptions
     * are judged again once this commits (a colleague who handed it back, the agent of one that ended, an agent it was
     * taken from).
     *
     * @param agentBefore the agent it had before the change; whoever it went to is told through
     *                    {@link ChatAccess#rowRecipients} like everyone who reads it
     */
    public void changed(Conversation c, UUID agentBefore) {
        changed(c, agentBefore, null);
    }

    /** {@link #changed(Conversation, UUID)} of a change {@code by} made: whoever it was given to is told (D10 B1). */
    public void changed(Conversation c, UUID agentBefore, UUID by) {
        if (c.assignedAgentId() != null && !Objects.equals(agentBefore, c.assignedAgentId())) {
            staffNotices.given(c, by);
        }
        Instant now = clock.instant();
        broadcaster.conversation(c.id(), new ChatEvent(ChatEvent.CONVERSATION_UPDATED, c.id(),
                views.rows(List.of(c), null, null).get(0), now));
        tellStaff(c, now);
        if (!Objects.equals(agentBefore, c.assignedAgentId()) || c.status().isEnded()) {
            revocations.afterCommit(c.id(), "conversation " + c.id()
                    + (c.status().isEnded() ? " ended" : " changed hands"));
        }
    }

    /** The customer's portal account, told of every message on its own queue. */
    public List<UUID> customerAccounts(Conversation c) {
        return customers.findById(c.customerId()).map(CustomerSummary::userId).filter(Objects::nonNull)
                .map(List::of).orElse(List.of());
    }

    /**
     * The staff side of a change: the queue topic is told that it changed, with nothing of it (every staff member
     * follows it, QUYET-DINH A5); the full staff row - status, agent, last message, internal note included - goes only
     * to the user queues of the agent, the customer's working owner and the cover in force, who read it. Who they are
     * is read once this transaction committed ({@link ChatAccess#rowRecipientsNow}), never before: a recipient worked
     * out here, before the commit, could have lost the customer to a change that committed in between.
     */
    private void tellStaff(Conversation c, Instant now) {
        broadcaster.inbox(c.id(), now);
        ChatEvent row = new ChatEvent(ChatEvent.CONVERSATION_UPDATED, c.id(), views.staffBroadcastRow(c), now);
        UUID conversationId = c.id();
        broadcaster.toReaders(row, () -> access.rowRecipientsNow(conversationId));
    }
}
