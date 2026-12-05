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
        return open(customerId, subject, opener, about, assignTo, continuedFromId, clockRunning, null);
    }

    /**
     * {@link #open(UUID, String, Actor, List, UUID, UUID, boolean)} as the conversation of {@code projectId}, or the
     * general one for null (design §7.0). The caller holds {@link ConversationRepository#lockOpening} and found none
     * open for that project: {@link #openOfProject} is the way in; {@code uk_conversation_open_project} /
     * {@code uk_conversation_open_general} refuse a second one if it did not.
     */
    public Conversation open(UUID customerId, String subject, Actor opener, List<ContextResolver.Resolved> about,
                             UUID assignTo, UUID continuedFromId, boolean clockRunning, UUID projectId) {
        Instant now = clock.instant();
        UUID orderId = about.isEmpty() || about.get(0).ref().kind() != ContextKind.ORDER ? null
                : about.get(0).ref().id();
        Conversation.Due due = clockRunning ? due(now) : Conversation.Due.NONE;
        Conversation c = Conversation.open(Identifiers.newId(), customerId, subject, orderId, opener, continuedFromId,
                now, due, projectId);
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
     * The customer's conversation under its row lock, for a write that may bring an ended one back to life (a message,
     * a file within its reopen window). Takes {@code chat-open:<customer>} first, as an open does, so the check below
     * and a card opening the project's conversation meanwhile cannot both pass.
     *
     * @throws BusinessException {@code CHAT_CONVERSATION_ENDED} with {@code details.openConversationId} when it ended and
     *                           its project (or the general scope) has another conversation open now: the customer
     *                           writes there (design §7.0, one open conversation per project)
     */
    public Conversation lockOwnToWrite(UUID conversationId, UUID customerId) {
        conversations.lockOpening(customerId);
        Conversation c = lockOwn(conversationId, customerId);
        if (c.status().isEnded()) {
            openElsewhere(c).ifPresent(open -> {
                throw new BusinessException(ErrorCode.CHAT_CONVERSATION_ENDED,
                        ErrorCode.CHAT_CONVERSATION_ENDED.defaultMessage(), List.of(),
                        java.util.Map.of("openConversationId", open.id()));
            });
        }
        return c;
    }

    /** Another conversation of {@code c}'s project (or general scope) that has not ended; the caller holds chat-open. */
    public Optional<Conversation> openElsewhere(Conversation c) {
        return conversations.findOpenOfProject(c.customerId(), c.projectId()).filter(open -> !open.id().equals(c.id()));
    }

    /** What {@link #openOfProject} gave: the project's conversation that was open, or the one it opened. */
    public record Scoped(Conversation conversation, boolean reused) {
    }

    /**
     * The customer's one open conversation of {@code projectId} - their general one for null - under its row lock, or a
     * new one when none is open (owner decision Q8, design §7.0: one conversation per project plus one general, so a
     * project's cards and messages always meet in the same thread). The documents of {@code about} not on it yet are
     * attached. Takes {@code chat-open:<customer>} first ({@link ConversationRepository#lockOpening}, lock order in
     * {@code chat/package-info.java}): two writers that both find none would otherwise both open one, and the second
     * would fail on {@code uk_conversation_open_project}.
     *
     * @param continuedFromId the ended conversation a new one continues; null for none (ignored when one is open)
     */
    public Scoped openOfProject(UUID customerId, UUID projectId, String subject, Actor opener,
                                List<ContextResolver.Resolved> about, UUID assignTo, UUID continuedFromId,
                                boolean clockRunning) {
        conversations.lockOpening(customerId);
        Optional<Conversation> open = conversations.findOpenOfProject(customerId, projectId);
        if (open.isPresent()) {
            Conversation c = lock(open.get().id());
            for (ContextResolver.Resolved document : about) {
                attach(c, document.ref(), opener.isCustomer() || opener.isStaff() ? opener : Actor.system());
            }
            return new Scoped(c, true);
        }
        return new Scoped(open(customerId, subject, opener, about, assignTo, continuedFromId, clockRunning,
                projectId), false);
    }

    /**
     * Attaches {@code ref} to {@code c} unless it is there already, as {@code by}. The first context of a conversation
     * is its primary one.
     *
     * @return the context's id
     */
    public UUID attach(Conversation c, com.stockflow.chat.internal.domain.ContextRef ref, Actor by) {
        Optional<ConversationContext> existing = conversations.findContext(c.id(), ref);
        if (existing.isPresent()) {
            return existing.get().id();
        }
        Instant now = clock.instant();
        boolean first = conversations.contextsOf(c.id()).isEmpty();
        ConversationContext attached = conversations.attach(new ConversationContext(Identifiers.newId(), c.id(), ref,
                first, by.userId(), now));
        c.contextAttached(by, attached.id(), now);
        conversations.append(c.pullLog());
        return attached.id();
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
        Optional<ChatMessage> earlier = replayOf(c, sender, clientMessageId, text);
        if (earlier.isPresent()) {
            return new Posted(earlier.get(), true);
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
     * The message a retried send of {@code c} already stored ({@link #post}): the same client id, by the same person,
     * saying the same; empty for a first send. A caller that judges anything about the new message before posting it
     * - the deal it is tagged with, which the writer may no longer see - asks this first, so a retry gets back what
     * the first attempt stored rather than a refusal of what no longer matters.
     *
     * @throws BusinessException {@code CHAT_CLIENT_MESSAGE_ID_REUSED} for the same client id on anything else
     */
    public Optional<ChatMessage> replayOf(Conversation c, Actor sender, String clientMessageId, String text) {
        String clientId = clientMessageId == null || clientMessageId.isBlank() ? null : clientMessageId.strip();
        Optional<ChatMessage> earlier = messages.findByClientMessageId(c.id(), clientId);
        if (earlier.isPresent()) {
            ChatMessage first = earlier.get();
            if (Objects.equals(first.senderId(), sender.userId()) && first.senderType() == sender.type()
                    && first.sameText(text)) {
                return earlier;
            }
            throw new BusinessException(ErrorCode.CHAT_CLIENT_MESSAGE_ID_REUSED);
        }
        return Optional.empty();
    }

    /**
     * Stores a message copied into {@code c} (locked by the caller) without what a person's message does: no state
     * moves, no read marker, nobody belled - a message Sales moved from another conversation (design §7.0) was already
     * read and answered where it was written. Both sides' clients are told it is there.
     */
    public ChatMessage storeCopy(Conversation c, LongFunction<ChatMessage> build) {
        Instant now = clock.instant();
        long seq = c.acceptSystemMessage(now);
        conversations.save(c);
        ChatMessage stored = messages.save(build.apply(seq));
        conversations.append(c.pullLog());
        broadcaster.message(ChatEvent.MESSAGE_CREATED, views.message(stored), customerAccounts(c));
        tellStaff(c, now);
        return stored;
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
        tellBothSides(c, now);
        if (!Objects.equals(agentBefore, c.assignedAgentId()) || c.status().isEnded()) {
            revocations.afterCommit(c.id(), "conversation " + c.id()
                    + (c.status().isEnded() ? " ended" : " changed hands"));
        }
    }

    /**
     * The system's SLA flagging of {@code c} (a late first answer, a late resolution): the markers and the log line are
     * stored, the clients are told, and the row is NOT stamped as changed - nobody did anything to the conversation, so
     * it keeps its place in the queue (owner decision CHAT-SORT-0512).
     */
    public void flagged(Conversation c, UUID agentBefore) {
        conversations.saveAlerts(c);
        conversations.append(c.pullLog());
        changed(c, agentBefore);
    }

    /**
     * A change of the conversation that is neither a message nor a move of its own state: one of its cards was acted
     * on or moved with its document. Stamps the row as changed - so the queue, which lists the row changed last first,
     * puts it up - and tells both sides and the staff queue as any change is told. The caller holds the conversation's
     * lock. Nobody is handed anything and no subscription is judged again: the agent and the status are as they were.
     */
    public void touched(Conversation c) {
        Instant now = clock.instant();
        conversations.touch(c, now);
        tellBothSides(c, now);
    }

    private void tellBothSides(Conversation c, Instant now) {
        broadcaster.conversation(c.id(), new ChatEvent(ChatEvent.CONVERSATION_UPDATED, c.id(),
                views.rows(List.of(c), null, null).get(0), now));
        tellStaff(c, now);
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
