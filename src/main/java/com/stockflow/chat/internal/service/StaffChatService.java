package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.Audience;
import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.CardState;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.ContextRef;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationContext;
import com.stockflow.chat.internal.domain.ConversationEventType;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.chat.internal.domain.ConversationStatus;
import com.stockflow.chat.internal.domain.InboxFilter;
import com.stockflow.chat.internal.domain.ReadScope;
import com.stockflow.chat.internal.domain.Slice;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.SalesStaff;
import com.stockflow.identity.api.StaffMember;
import com.stockflow.payment.api.PaymentService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The staff's side of the chat in the back office (kltn-docs 16 §4): the queue, a conversation with the customer beside
 * it, answering, internal notes, taking and handing conversations on, and the moves of 16 §5.
 *
 * <p>Every method starts with {@link ChatCallers#staff}, which refuses a portal account before anything is read or
 * validated: the CUSTOMER role holds the same {@code chat-conversations} permission for its own side. A staff member
 * reads only the conversations {@link ChatAccess} lets them read (role screens §C-C): the lists are filtered to them,
 * and a single conversation they may not read answers {@code CHAT_CONVERSATION_NOT_FOUND}, the answer for one that does
 * not exist (A2) - on every path, the writes included: looking at it, its log, writing a note in it, marking it read,
 * editing a message in it, answering the customer, sending a file or a card, handing it on, moving its status, taking
 * it when it is someone's already. The read is judged first, under the conversation's lock, before any rule of the
 * write: a write's own refusal - not the assignee, ended, not a move from here - would otherwise tell a person who may
 * not read the conversation that it exists and what state it is in, and a write that answers with the conversation
 * would hand it over outright (review finding BLOCKER-1: the agent left on an ended conversation was not in charge of
 * reading it, yet {@code claim} and {@code assignment} answered with its full detail). Answering the customer and moving
 * the conversation along are then the agent in charge's, or a chat supervisor's - the aggregate's rule. Taking one
 * nobody has keeps its own rule ({@link #claim}).</p>
 *
 * <p>Who writes to the customer and who moves the conversation along are two rules since the chat overhaul
 * (CHAT-HOP-DONG D6.3, 16 BR-12): {@link Conversation#answers} and {@link Conversation#steers}. A supervisor steers
 * every conversation but answers only one escalated to them or with no agent; otherwise they take it over first (the
 * assignment to themselves).</p>
 *
 * <p><b>Lock order</b> ({@code chat/package-info.java}): the conversation {@code FOR UPDATE} → its internal questions
 * {@code FOR UPDATE} (by id) → message and card rows → read markers; customer, identity and order reads (plain) after
 * the lock. A merge locks both conversations in ascending id first ({@link ConversationMerger}).</p>
 */
@Service
@Transactional
public class StaffChatService {

    private static final int MAX_MENTIONS = 20;

    private final ChatCallers callers;
    private final ConversationRepository conversations;
    private final ConversationWriter writer;
    private final ChatReading reading;
    private final ContextResolver contexts;
    private final AgentDirectory agents;
    private final ChatPresence presence;
    private final ChatViews views;
    private final CustomerService customers;
    private final ChatBroadcaster broadcaster;
    private final ChatProperties properties;
    private final ChatCards cards;
    private final ChatMessageRepository messages;
    private final CannedResponses canned;
    private final PaymentService payments;
    private final ChatOwnership ownership;
    private final ChatAccess access;
    private final SalesStaff salesStaff;
    private final InternalRequests internalRequests;
    private final ConversationMerger merger;
    private final ChatStaffNotices notices;
    private final IdentityService identity;
    private final ChatDeals deals;
    private final Clock clock;

    public StaffChatService(ChatCallers callers, ConversationRepository conversations, ConversationWriter writer,
                            ChatReading reading, ContextResolver contexts, AgentDirectory agents,
                            ChatPresence presence, ChatViews views, CustomerService customers,
                            ChatBroadcaster broadcaster, ChatProperties properties, ChatCards cards,
                            ChatMessageRepository messages, CannedResponses canned, PaymentService payments,
                            ChatOwnership ownership, ChatAccess access, SalesStaff salesStaff,
                            InternalRequests internalRequests, ConversationMerger merger, ChatStaffNotices notices,
                            IdentityService identity, ChatDeals deals, Clock clock) {
        this.deals = deals;
        this.internalRequests = internalRequests;
        this.merger = merger;
        this.notices = notices;
        this.identity = identity;
        this.ownership = ownership;
        this.access = access;
        this.salesStaff = salesStaff;
        this.cards = cards;
        this.messages = messages;
        this.canned = canned;
        this.payments = payments;
        this.callers = callers;
        this.conversations = conversations;
        this.writer = writer;
        this.reading = reading;
        this.contexts = contexts;
        this.agents = agents;
        this.presence = presence;
        this.views = views;
        this.customers = customers;
        this.broadcaster = broadcaster;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * What the queue is asked for.
     *
     * @param mine       only the caller's own conversations
     * @param unassigned only those nobody has
     * @param overdue    only those whose first answer or resolution is late (BR-09)
     * @param unread     only those in which the caller has an unread message, as the badge counts them
     *                   ({@link #unread}); every status unless {@code statuses} says otherwise
     * @param awaitingReply only the open ones the caller answers for - assigned to them, or of a customer they own or
     *                   cover today - whose customer's last message nobody answered yet
     *                   ({@link InboxFilter.AwaitingReply}, CHAT-HOP-DONG D12.1): "Khách đang chờ trả lời"
     * @param sort       the order (D12.1); null for the priority order
     * @param snoozed    the caller's snoozes (D8): hidden by default
     * @param mentioned  only those with a note mentioning the caller after their read marker (D12.5)
     * @param waitingOn  only those waiting on one of these (D12.1); empty for any
     * @param escalatedToMe only the escalated ones naming the caller (D6)
     * @param projectId  only the conversation of this design project (design §7.0); null for any
     */
    public record InboxQuery(Set<ConversationStatus> statuses, boolean mine, boolean unassigned, boolean overdue,
                             UUID customerId, ContextRef about, boolean unread, boolean awaitingReply, int page,
                             Integer size, InboxFilter.Sort sort, InboxFilter.Snoozed snoozed, boolean mentioned,
                             Set<Conversation.WaitingOn> waitingOn, boolean escalatedToMe, UUID projectId) {

        /** Without the project filter. */
        public InboxQuery(Set<ConversationStatus> statuses, boolean mine, boolean unassigned, boolean overdue,
                          UUID customerId, ContextRef about, boolean unread, boolean awaitingReply, int page,
                          Integer size, InboxFilter.Sort sort, InboxFilter.Snoozed snoozed, boolean mentioned,
                          Set<Conversation.WaitingOn> waitingOn, boolean escalatedToMe) {
            this(statuses, mine, unassigned, overdue, customerId, about, unread, awaitingReply, page, size, sort,
                    snoozed, mentioned, waitingOn, escalatedToMe, null);
        }

        /** Without the conditions of D8 and D12. */
        public InboxQuery(Set<ConversationStatus> statuses, boolean mine, boolean unassigned, boolean overdue,
                          UUID customerId, ContextRef about, boolean unread, boolean awaitingReply, int page,
                          Integer size) {
            this(statuses, mine, unassigned, overdue, customerId, about, unread, awaitingReply, page, size, null,
                    null, false, Set.of(), false);
        }

        /** Without {@code awaitingReply}. */
        public InboxQuery(Set<ConversationStatus> statuses, boolean mine, boolean unassigned, boolean overdue,
                          UUID customerId, ContextRef about, boolean unread, int page, Integer size) {
            this(statuses, mine, unassigned, overdue, customerId, about, unread, false, page, size);
        }
    }

    /**
     * The queue, of the conversations the caller may read ({@link ChatAccess#scopeOf}): the one changed last first
     * unless the caller asks for another order ({@link InboxFilter.Sort}).
     */
    @Transactional(readOnly = true)
    public PageResponse<ChatConversationView> inbox(CurrentUser user, InboxQuery query) {
        Actor staff = callers.staff(user);
        int size = properties.pageSize(query.size(), 20);
        int page = Math.max(0, query.page());
        Slice<Conversation> slice = conversations.inbox(new InboxFilter(query.statuses(),
                query.mine() ? user.userId() : null, query.unassigned(), query.overdue(), query.customerId(),
                query.about(), access.scopeOf(user), query.unread() ? user.userId() : null,
                query.awaitingReply() ? new InboxFilter.AwaitingReply(user.userId(), access.answersFor(user)) : null,
                query.sort(), query.snoozed() == null ? InboxFilter.Snoozed.EXCLUDE : query.snoozed(),
                user.userId(), query.mentioned() ? user.userId() : null, query.waitingOn(),
                query.escalatedToMe() ? user.userId() : null, query.projectId()), clock.instant(), page, size);
        return PageResponse.of(views.rows(slice.items(), user.userId(), staff), page, size, slice.total());
    }

    /** The scope tabs' counts (D12.7: the mockup's "Của tôi 3"), each the count of the list that tab shows. */
    public record InboxCounts(long mine, long mineWaitingOnSales, long queue, long overdue, long mentions,
                              long snoozed, long escalatedToMe, long internalRequestsAssigned) {
    }

    /**
     * {@link InboxCounts}: the tabs' counts in one statement over the caller's read scope, as each tab's list counts
     * them ({@link ConversationRepository#inboxCounts}), and the open questions asked of them in another.
     */
    @Transactional(readOnly = true)
    public InboxCounts inboxCounts(CurrentUser user) {
        callers.staff(user);
        ConversationRepository.InboxCounts n = conversations.inboxCounts(access.scopeOf(user), user.userId(),
                clock.instant());
        return new InboxCounts(n.mine(), n.mineWaitingOnSales(), n.queue(), n.overdue(), n.mentions(), n.snoozed(),
                n.escalatedToMe(), internalRequests.openAssignedTo(user.userId()));
    }

    /**
     * Staff open a conversation with a customer themselves (16 §4.1 step 1), about a document of that customer
     * (BR-02). Strict mode (16 BR-12, sales-owner plan BR-S12): the customer's owner, their cover today, a manager or a
     * chat supervisor - anyone when the customer has no active owner; another salesperson is refused
     * {@code CUSTOMER_OWNED_BY_OTHER_SALES}. The owner or cover who opens it has it; opened by a manager it goes to
     * whoever acts for the customer, one customer one contact ({@link ChatOwnership#agentForOpening}).
     *
     * <p>One conversation per project plus one general (owner decision Q8, design §7.0): about a document of a project
     * it is that project's conversation, else the general one; one already open is reused - the document attached, the
     * view saying {@code reused} - and the message, when given, posted into it by the rules of a reply.</p>
     *
     * <p>A reused conversation nobody has yet (queued) is taken by the opener when the opening rule gives it to them
     * ({@link ChatOwnership#agentForOpening}), as a new one would be given. One someone else answers is not taken
     * from them: it is returned with the message not posted, {@code messageNotSent = NOT_ASSIGNEE} - the open is
     * not refused for it (audit round 2 C5: a 409 here lost the open and the text both).</p>
     */
    public ChatConversationView open(CurrentUser user, UUID customerId, String subject, ContextRef about,
                                     String text, String clientMessageId) {
        Actor staff = callers.staff(user);
        if (customerId == null || customers.findById(customerId).isEmpty()) {
            throw new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND);
        }
        UUID assignTo = ownership.agentForOpening(staff, customerId);
        List<ContextResolver.Resolved> resolved = about == null ? List.of()
                : List.of(contexts.requireOwnedBy(about, customerId, false));
        UUID projectId = resolved.isEmpty() ? null : contexts.projectOf(resolved.get(0)).orElse(null);
        ConversationWriter.Scoped scoped = writer.openOfProject(customerId, projectId, subject, staff, resolved,
                assignTo, null, true);
        Conversation c = scoped.conversation();
        if (scoped.reused() && staff.userId().equals(assignTo) && c.claimableBy(staff)) {
            UUID before = c.assignedAgentId();
            if (c.claim(staff, clock.instant())) {
                ownership.claimed(staff, c);
                writer.save(c, before, staff.userId());
            }
        }
        boolean given = text != null && !text.isBlank();
        boolean notSent = given && scoped.reused() && !c.answerableBy(staff);
        if (given && !notSent) {
            reply(c, staff, text, clientMessageId, null, ChatDeals.Thread.NONE);
        }
        ChatConversationView view = views.detail(c, user.userId(), staff).withReused(scoped.reused());
        return notSent ? view.withMessageNotSent("NOT_ASSIGNEE") : view;
    }

    @Transactional(readOnly = true)
    public ChatConversationView get(CurrentUser user, UUID conversationId) {
        Actor staff = callers.staff(user);
        return views.detail(access.requireReadable(user, conversationId), user.userId(), staff);
    }

    /** Messages for the staff: internal notes included. */
    @Transactional(readOnly = true)
    public ChatMessagePage messages(CurrentUser user, UUID conversationId, Long before, Long since, Integer limit) {
        return messages(user, conversationId, before, since, limit, null);
    }

    /**
     * {@link #messages(CurrentUser, UUID, Long, Long, Integer)} of one deal or of the design topic only (chat by deal):
     * {@code deal} is its key, a quote or order id of it, or {@code DESIGN}; null or blank for every message.
     *
     * @throws BusinessException {@code CHAT_DEAL_NOT_FOUND} for a deal that is not the conversation's customer's
     */
    @Transactional(readOnly = true)
    public ChatMessagePage messages(CurrentUser user, UUID conversationId, Long before, Long since, Integer limit,
                                    String deal) {
        callers.staff(user);
        Conversation c = access.requireReadable(user, conversationId);
        return reading.page(c, Audience.STAFF, before, since, limit, deals.require(c, deal, false, false));
    }

    /**
     * A text to the customer, by the agent in charge or a supervisor; the first one stops the first-response clock.
     *
     * @param contextId the conversation's context the answer is about; null for none in particular
     */
    public ChatMessageView reply(CurrentUser user, UUID conversationId, String text, String clientMessageId,
                                 UUID contextId) {
        return reply(user, conversationId, text, clientMessageId, contextId, null);
    }

    /**
     * {@link #reply(CurrentUser, UUID, String, String, UUID)}, or a saved reply sent with its variables filled from
     * this conversation ({@code cannedResponseId}; {@code text} is then left out).
     */
    public ChatMessageView reply(CurrentUser user, UUID conversationId, String text, String clientMessageId,
                                 UUID contextId, UUID cannedResponseId) {
        return reply(user, conversationId, text, clientMessageId, contextId, cannedResponseId, null, null);
    }

    /**
     * {@link #reply(CurrentUser, UUID, String, String, UUID, UUID)} quoting {@code replyToId} and of a deal (chat by
     * deal, {@link ChatDeals#thread}): the deal of the message quoted when it has one, else {@code deal}.
     *
     * @throws BusinessException {@code CHAT_MESSAGE_NOT_FOUND} for a message quoted that is not this conversation's;
     *                           {@code VALIDATION_FAILED} for an internal note quoted; {@code CHAT_DEAL_NOT_FOUND}
     */
    public ChatMessageView reply(CurrentUser user, UUID conversationId, String text, String clientMessageId,
                                 UUID contextId, UUID cannedResponseId, UUID replyToId, String deal) {
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        String said = text;
        if (cannedResponseId != null) {
            user.require(ChatCallers.CANNED_RESPONSES, com.stockflow.common.security.Action.READ);
            said = canned.render(staff, cannedResponseId, c);
        }
        ChatDeals.Thread thread = deals.thread(c, Audience.STAFF, replyToId, deal);
        return views.message(reply(c, staff, said, clientMessageId, contextId, thread).message(), Audience.STAFF);
    }

    /**
     * An internal note (16 BR-07: never shown to the customer), naming the colleagues it asks (16 §4.6 step 16). Anyone
     * who reads the conversation may write one, at any time. Only colleagues who read it themselves may be mentioned
     * (QUYET-DINH A4): a mention pushes them the note, and a mention is no way around the read rule - anyone else
     * refuses the whole note {@code CHAT_MENTION_NOT_READER}, naming them, and nothing is stored; the conversation is
     * handed to them instead. Each one mentioned is told on their own queue.
     */
    public ChatMessageView note(CurrentUser user, UUID conversationId, String text, List<UUID> mentions,
                                String clientMessageId, UUID contextId) {
        return note(user, conversationId, text, mentions, clientMessageId, contextId, null, null);
    }

    /**
     * {@link #note(CurrentUser, UUID, String, List, String, UUID)} quoting {@code replyToId} - any message of the
     * conversation, a note too - and of a deal (chat by deal, {@link ChatDeals#thread}).
     */
    public ChatMessageView note(CurrentUser user, UUID conversationId, String text, List<UUID> mentions,
                                String clientMessageId, UUID contextId, UUID replyToId, String deal) {
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        Set<UUID> named = mentioned(mentions);
        access.requireReaders(c, named);
        UUID about = requireContext(c, contextId);
        ChatDeals.Thread thread = deals.thread(c, Audience.STAFF, replyToId, deal);
        ConversationWriter.Posted posted = writer.post(c, staff, clientMessageId, text,
                conversation -> conversation.acceptInternalNote(staff, clock.instant()),
                seq -> thread.place(ChatMessage.internalNote(Identifiers.newId(), c.id(), seq, staff, text, named,
                        CustomerChatService.blankToNull(clientMessageId), about, clock.instant())));
        ChatMessageView view = views.message(posted.message());
        if (!posted.replayed()) {
            c.logMessageAction(ConversationEventType.INTERNAL_NOTE, staff, posted.message().id(), about, null,
                    named.isEmpty() ? null : "{\"mentions\":" + named.stream().map(id -> "\"" + id + "\"").toList()
                            + "}", clock.instant());
            conversations.append(c.pullLog());
            // D10 B8 (F8): a colleague who is offline still learns of the mention, on the bell.
            notices.mentioned(c, posted.message().id(), staff.userId(), named);
            Set<UUID> told = named.stream().filter(id -> !id.equals(staff.userId())).collect(
                    java.util.stream.Collectors.toUnmodifiableSet());
            if (!told.isEmpty()) {
                // Judged again once this commits: a colleague who stopped reading in between is not pushed the note.
                UUID conversation = c.id();
                broadcaster.toReaders(new ChatEvent(ChatEvent.MESSAGE_CREATED, c.id(), view, clock.instant()),
                        () -> access.readersNow(conversation, told));
            }
        }
        return view;
    }

    /**
     * The caller takes a conversation nobody has (16 §4.1 step 2). A salesperson who takes one of a customer with no
     * active owner becomes the owner (16 BR-13, BR-S05); one of a customer another salesperson owns is refused
     * {@code CUSTOMER_UNASSIGNED_CLAIM_ONLY} (case 18) - see {@link ChatOwnership#claimed}. Taking one that is the
     * caller's already changes nothing.
     *
     * <p>A conversation the caller may not read answers {@code CHAT_CONVERSATION_NOT_FOUND}, whatever its state: the
     * agent left on an ended conversation of a customer they no longer act for does not read it, and "taking" it again
     * must not hand them its detail; and a queued one of a customer another salesperson owns is not theirs to see at
     * all - the 409 of case 18 naming the owner would say it exists and whose it is (lead decision on review question
     * Q1). That 409 is left for a caller who reads the conversation and still may not take it.</p>
     */
    public ChatConversationView claim(CurrentUser user, UUID conversationId) {
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        UUID before = c.assignedAgentId();
        if (c.claim(staff, clock.instant())) {
            ownership.claimed(staff, c);
            writer.save(c, before, staff.userId());
        }
        return views.detail(c, user.userId(), staff);
    }

    /**
     * Hands the conversation to {@code agentId}: a supervisor assigning one from the queue, or the agent in charge (or
     * a supervisor) transferring it - with its contexts, notes and history, which are the conversation's.
     *
     * @throws BusinessException {@code CHAT_AGENT_NOT_AVAILABLE} when {@code agentId} does not answer customers
     */
    public ChatConversationView assign(CurrentUser user, UUID conversationId, UUID agentId, String note) {
        Actor staff = callers.staff(user);
        if (!agents.answersCustomers(agentId)) {
            throw new BusinessException(ErrorCode.CHAT_AGENT_NOT_AVAILABLE);
        }
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        UUID before = c.assignedAgentId();
        c.handTo(staff, agentId, CustomerChatService.blankToNull(note), clock.instant());
        writer.save(c, before, staff.userId());
        return views.detail(c, user.userId(), staff);
    }

    /** A move of 16 §5 with no supervisor named and no question inline: every move but the two that need one. */
    public ChatConversationView changeStatus(CurrentUser user, UUID conversationId, ConversationStatus target,
                                             String reason) {
        return changeStatus(user, conversationId, target, reason, null, null);
    }

    /**
     * A move of 16 §5 asked by who steers the conversation (its agent or a supervisor): waiting, escalating (with why),
     * resolving.
     * <ul>
     *   <li>ESCALATED names its supervisor ({@code targetUserId}, D6): an active holder of
     *       {@code chat-supervision:UPDATE} and {@code :READ}, else {@code CHAT_ESCALATION_TARGET_INVALID}; they are
     *       told (B3).</li>
     *   <li>WAITING_ON_INTERNAL waits on an internal question (D4): asked inline ({@code question}), or one already
     *       open, else {@code CHAT_INTERNAL_REQUEST_REQUIRED}. Asked while already waiting, the question is added.</li>
     *   <li>RESOLVED withdraws the open questions (their people told) and asks for a rating.</li>
     *   <li>A supervisor taking it out of ESCALATED tells its agent (B4).</li>
     * </ul>
     */
    public ChatConversationView changeStatus(CurrentUser user, UUID conversationId, ConversationStatus target,
                                             String reason, UUID targetUserId, InternalRequests.Ask question) {
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        ConversationStatus from = c.status();
        if (target == ConversationStatus.WAITING_ON_INTERNAL) {
            waitOnInternal(c, staff, reason, question);
            return views.detail(c, user.userId(), staff);
        }
        if (target == ConversationStatus.ESCALATED && (targetUserId == null || !supervisorIds().contains(targetUserId))) {
            throw new BusinessException(ErrorCode.CHAT_ESCALATION_TARGET_INVALID);
        }
        c.changeStatus(staff, target, reason, targetUserId, clock.instant(), properties.reopenWindow(), false);
        if (target == ConversationStatus.RESOLVED) {
            internalRequests.withdrawOnEnd(c, staff);
        }
        writer.save(c, c.assignedAgentId(), staff.userId());
        if (from == ConversationStatus.RESOLVED) {
            cards.closeSurveysUnlessResolved(c);   // audit B1
        }
        if (target == ConversationStatus.ESCALATED) {
            notices.escalated(c, staff.userId());
        } else if (from == ConversationStatus.ESCALATED) {
            notices.escalationReturned(c, staff.userId());
        }
        if (target == ConversationStatus.RESOLVED && c.csatSubmittedAt() == null) {
            askForRating(c);
        }
        return views.detail(c, user.userId(), staff);
    }

    /** {@link #changeStatus} to WAITING_ON_INTERNAL (D4): the inline question first, then the move. */
    private void waitOnInternal(Conversation c, Actor staff, String reason, InternalRequests.Ask question) {
        if (question != null) {
            internalRequests.open(c, staff, new InternalRequests.Ask(question.assigneeId(), question.question(),
                    question.contextId(), false));
        }
        ConversationStatus status = c.status();
        if (status == ConversationStatus.WAITING_ON_INTERNAL && question != null) {
            return;
        }
        boolean movable = status == ConversationStatus.ACTIVE || status == ConversationStatus.ASSIGNED
                || status == ConversationStatus.REOPENED || status == ConversationStatus.WAITING_ON_CUSTOMER;
        if (!movable) {
            // The aggregate refuses it with the right reason: not a move from here, not theirs, no question.
            c.changeStatus(staff, ConversationStatus.WAITING_ON_INTERNAL, reason, null, clock.instant(),
                    properties.reopenWindow(), false);
        }
        if (!c.steers(staff)) {
            throw new BusinessException(ErrorCode.CHAT_NOT_ASSIGNEE);
        }
        if (question == null && !internalRequests.hasOpen(c.id())) {
            throw new BusinessException(ErrorCode.CHAT_INTERNAL_REQUEST_REQUIRED);
        }
        internalRequests.waitOn(c, staff);
    }

    /**
     * Merges {@code conversationId} into {@code targetId} (D7): the target's detail comes back. Both must be readable
     * by the caller, else 404 as for none; the rules are {@link ConversationMerger}'s. Audited (D7 step 12).
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "chat-conversation", resourceId = "#conversationId")
    public ChatConversationView merge(CurrentUser user, UUID conversationId, UUID targetId) {
        Actor staff = callers.staff(user);
        if (targetId == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Name the conversation to merge into")
                    .localized("refusal.chat.mergeSelf");
        }
        Conversation[] both = merger.lockBoth(conversationId, targetId);
        access.requireReadable(user, both[0]);
        access.requireReadable(user, both[1]);
        Conversation target = merger.merge(staff, both[0], both[1]);
        return views.detail(target, user.userId(), staff);
    }

    /** The conversations of the same customer {@code conversationId} may be merged into by the caller, oldest first. */
    @Transactional(readOnly = true)
    public List<ChatConversationView> mergeCandidates(CurrentUser user, UUID conversationId) {
        Actor staff = callers.staff(user);
        Conversation c = access.requireReadable(user, conversationId);
        List<Conversation> found = merger.candidates(staff, c).stream().filter(other -> access.mayRead(user, other))
                .toList();
        return views.rows(found, user.userId(), staff);
    }

    /** The agent's reminder (D8): only their own open conversation, between the configured bounds. */
    public ChatConversationView snooze(CurrentUser user, UUID conversationId, java.time.Instant until) {
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        c.snooze(staff, until, clock.instant(), properties.snoozeMin(), properties.snoozeMax());
        writer.save(c, c.assignedAgentId(), staff.userId());
        return views.detail(c, user.userId(), staff);
    }

    /** The agent cancels their reminder (D8). */
    public ChatConversationView unsnooze(CurrentUser user, UUID conversationId) {
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        c.unsnooze(staff, clock.instant());
        writer.save(c, c.assignedAgentId(), staff.userId());
        return views.detail(c, user.userId(), staff);
    }

    /** What {@link #reopen} did: the same conversation reopened, or a new one continuing it. */
    public record Reopened(ChatConversationView conversation, boolean continued) {
    }

    /**
     * Sales reopen an ended conversation (D9 [OWNER] O7, default adopted): inside its reopen window, RESOLVED or
     * AUTO_CLOSED → REOPENED → ACTIVE (two stored moves), the resolution clock not restarted, an open rating card
     * closed; past the window or closed for good, a new conversation continuing it, about its documents, opened as Sales
     * open one ({@link ChatOwnership#agentForOpening}). A merged conversation is never reopened: its target is returned.
     *
     * An ended one whose project has another conversation open now returns that one (design §7.0: one open per
     * project), as the customer's reopen does.
     *
     * @throws BusinessException {@code CHAT_NOT_ASSIGNEE}; {@code CHAT_TRANSITION_NOT_ALLOWED} for an open one
     */
    public Reopened reopen(CurrentUser user, UUID conversationId) {
        Actor staff = callers.staff(user);
        Conversation peek = access.requireReadable(user, conversationId);
        // Lock order: chat-open:<customer> before the row (chat/package-info.java).
        conversations.lockOpening(peek.customerId());
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        if (c.mergedIntoId() != null) {
            return new Reopened(views.detail(access.requireReadable(user, c.mergedIntoId()), user.userId(), staff),
                    false);
        }
        java.time.Instant now = clock.instant();
        if (!c.status().isEnded()) {
            throw new BusinessException(ErrorCode.CHAT_TRANSITION_NOT_ALLOWED, "The conversation has not ended")
                    .localized("refusal.chat.notAMove", c.status(), ConversationStatus.REOPENED);
        }
        if (!c.steers(staff)) {
            throw new BusinessException(ErrorCode.CHAT_NOT_ASSIGNEE);
        }
        Optional<Conversation> elsewhere = writer.openElsewhere(c);
        if (elsewhere.isPresent()) {
            return new Reopened(views.detail(access.requireReadable(user, elsewhere.get().id()), user.userId(), staff)
                    .withReused(true), false);
        }
        if (c.reopensAt(now)) {
            UUID before = c.assignedAgentId();
            c.reopenByStaff(staff, now);
            writer.persist(c);
            c.resumeAfterReopen(staff, now);
            writer.save(c, before, staff.userId());
            cards.closeSurveysUnlessResolved(c);
            return new Reopened(views.detail(c, user.userId(), staff), false);
        }
        UUID assignTo = ownership.agentForOpening(staff, c.customerId());
        List<ContextResolver.Resolved> about = new java.util.ArrayList<>();
        List<ConversationContext> earlier = new java.util.ArrayList<>(conversations.contextsOf(c.id()));
        earlier.sort((a, b) -> Boolean.compare(b.primary(), a.primary()));
        for (ConversationContext context : earlier) {
            contexts.find(context.ref()).filter(found -> found.customerId() == null
                    || found.customerId().equals(c.customerId())).ifPresent(about::add);
        }
        Conversation next = writer.open(c.customerId(), c.subject(), staff, about, assignTo, c.id(), true,
                c.projectId());
        return new Reopened(views.detail(next, user.userId(), staff), true);
    }

    /** A chat supervisor someone may escalate to (D6): an active holder of supervision UPDATE and READ. */
    public record Supervisor(UUID userId, String name, boolean online) {
    }

    /** The active chat supervisors, online first, then by name: the escalation dialog (D6.1). */
    @Transactional(readOnly = true)
    public List<Supervisor> supervisors(CurrentUser user) {
        callers.staff(user);
        Set<UUID> ids = supervisorIds();
        Map<UUID, String> names = agents.names(ids);
        return ids.stream().map(id -> new Supervisor(id, names.get(id), presence.isOnline(id)))
                .sorted(Comparator.comparing(Supervisor::online).reversed()
                        .thenComparing(s -> s.name() == null ? "" : s.name()))
                .toList();
    }

    /**
     * The colleagues who may be asked an internal question (D4), by name: active holders of
     * {@code chat-internal-requests:UPDATE}, the caller left out, picked from the first
     * {@link IdentityService#MAX_STAFF_PICKED} active staff matching {@code q}; who of them holds the permission is one
     * statement for them all.
     */
    @Transactional(readOnly = true)
    public List<ChatStaffView> consultees(CurrentUser user, String q, Integer limit) {
        callers.staff(user);
        int wanted = Math.max(1, Math.min(limit == null ? STAFF_PICKED : limit, IdentityService.MAX_STAFF_PICKED));
        List<StaffMember> found = agents.staff(q, IdentityService.MAX_STAFF_PICKED);
        Set<UUID> holders = internalRequests.answeringAmong(found.stream().map(StaffMember::userId).toList());
        return found.stream()
                .filter(member -> !member.userId().equals(user.userId()) && holders.contains(member.userId()))
                .limit(wanted).map(StaffChatService::staffView).toList();
    }

    /** Active holders of {@code chat-supervision:UPDATE} and {@code :READ} (the aggregate's "supervisor", D6). */
    private Set<UUID> supervisorIds() {
        Set<UUID> update = identity.notificationRecipientsHolding(ChatCallers.SUPERVISION + ":UPDATE", null).stream()
                .map(com.stockflow.identity.api.StaffContact::userId)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
        Set<UUID> read = identity.notificationRecipientsHolding(ChatCallers.SUPERVISION + ":READ", null).stream()
                .map(com.stockflow.identity.api.StaffContact::userId).collect(java.util.stream.Collectors.toSet());
        update.retainAll(read);
        return update;
    }

    /**
     * Sales attach a document of the conversation's customer to it (BR-02: never another customer's). Attaching one
     * already there changes nothing.
     */
    public ChatConversationView attachContext(CurrentUser user, UUID conversationId, ContextRef ref) {
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        if (ref == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Name the document: a kind and an id").localized("refusal.chat.contextIncomplete");
        }
        contexts.requireOwnedBy(ref, c.customerId(), false);
        if (conversations.findContext(c.id(), ref).isEmpty()) {
            boolean first = conversations.contextsOf(c.id()).isEmpty();
            ConversationContext attached = conversations.attach(new ConversationContext(Identifiers.newId(), c.id(),
                    ref, first, staff.userId(), clock.instant()));
            c.contextAttached(staff, attached.id(), clock.instant());
            writer.save(c, c.assignedAgentId());
        }
        return views.detail(c, user.userId(), staff);
    }

    public ChatReadMarkerView markRead(CurrentUser user, UUID conversationId, Long seq) {
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        return reading.markRead(c, staff, seq);
    }

    /** The conversation's log (16 BR-01), the oldest first. */
    @Transactional(readOnly = true)
    public List<ChatLogEntryView> log(CurrentUser user, UUID conversationId) {
        callers.staff(user);
        return views.log(conversations.logOf(access.requireReadable(user, conversationId).id()));
    }

    /**
     * The agent's badge: in the conversations in their charge that they still read, how many have something unread and
     * how many messages; and how many of the queue's conversations they may read wait for someone to take them. The
     * conversations counted are exactly those {@code GET /conversations?mine=true&unread=true} lists. One read scope
     * for both counts.
     */
    @Transactional(readOnly = true)
    public StaffUnread unread(CurrentUser user) {
        callers.staff(user);
        ReadScope scope = access.scopeOf(user);
        ChatMessageRepository.UnreadTotal mine = messages.unreadTotal(user.userId(), Audience.STAFF, null,
                user.userId(), scope);
        long queued = conversations.inbox(new InboxFilter(java.util.Set.of(ConversationStatus.NEW,
                ConversationStatus.QUEUED), null, true, false, null, null, scope, null), clock.instant(), 0, 1)
                .total();
        return new StaffUnread(mine.conversations(), mine.messages(), queued);
    }

    /** The staff badge: unread in the caller's conversations, and the unassigned queue they may read. */
    public record StaffUnread(long conversations, long messages, long queued) {
    }

    /** Who answers customers, by name, the online ones first: the assign and transfer dialog. */
    @Transactional(readOnly = true)
    public List<ChatAgentView> agents(CurrentUser user) {
        callers.staff(user);
        Set<UUID> ids = agents.agents();
        Map<UUID, String> names = agents.names(ids);
        return ids.stream().map(id -> new ChatAgentView(id, names.get(id), presence.isOnline(id)))
                .sorted(Comparator.comparing(ChatAgentView::online).reversed()
                        .thenComparing(agent -> agent.name() == null ? "" : agent.name()))
                .toList();
    }

    /**
     * The managers' board (sales-owner plan §10.4): every active salesperson, and anyone else who still has an open
     * conversation, with how many open conversations they have and how many of them are overdue (BR-09). The counts are
     * one grouped statement; the busiest first.
     */
    @Transactional(readOnly = true)
    public List<ChatAgentLoadView> workload(CurrentUser user) {
        callers.staff(user);
        Map<UUID, ChatAgentLoadView> rows = new LinkedHashMap<>();
        salesStaff.activeSalesAgents().forEach(agent -> rows.put(agent.userId(),
                new ChatAgentLoadView(agent.userId(), 0, 0)));
        conversations.openLoad(clock.instant()).forEach(load -> rows.put(load.agentId(),
                new ChatAgentLoadView(load.agentId(), load.open(), load.overdue())));
        return rows.values().stream()
                .sorted(Comparator.comparingLong(ChatAgentLoadView::openConversations).reversed()
                        .thenComparing(row -> row.userId().toString()))
                .toList();
    }

    /** How many colleagues the mention picker gets when the caller does not say. */
    private static final int STAFF_PICKED = 20;

    /**
     * Colleagues a note may mention (16 §4.6 step 16), by name: every active staff member (an account that is not a
     * customer's). At most {@code limit} - {@value #STAFF_PICKED} when not given, never more than
     * {@link IdentityService#MAX_STAFF_PICKED}: the picker narrows by typing.
     *
     * <p>With {@code conversationId}, only those who read that conversation - the people {@link #note} accepts in
     * {@code mentions} there (QUYET-DINH A4) - and {@code CHAT_CONVERSATION_NOT_FOUND} when the caller does not read it
     * either. The readers are picked from the first {@link IdentityService#MAX_STAFF_PICKED} matching names, each
     * asked {@link ChatAccess#mayReadAs}: a few statements per name, bounded by that cap.</p>
     */
    @Transactional(readOnly = true)
    public List<ChatStaffView> staff(CurrentUser user, String nameQuery, Integer limit, UUID conversationId) {
        callers.staff(user);
        int wanted = Math.max(1, Math.min(limit == null ? STAFF_PICKED : limit, IdentityService.MAX_STAFF_PICKED));
        List<StaffMember> found;
        if (conversationId == null) {
            found = agents.staff(nameQuery, wanted);
        } else {
            Conversation c = access.requireReadable(user, conversationId);
            found = agents.staff(nameQuery, IdentityService.MAX_STAFF_PICKED).stream()
                    .filter(member -> access.mayReadAs(member.userId(), c)).limit(wanted).toList();
        }
        return found.stream().map(StaffChatService::staffView).toList();
    }

    private static ChatStaffView staffView(StaffMember member) {
        List<ChatStaffView.Role> roles = member.roles().stream()
                .map(role -> new ChatStaffView.Role(role.code(), role.name())).toList();
        ChatStaffView.Role first = roles.isEmpty() ? null : roles.get(0);
        return new ChatStaffView(member.userId(), member.displayName(), first == null ? null : first.code(),
                first == null ? null : first.name(), roles);
    }

    /**
     * The CSAT survey card of a resolved conversation (16 §4.6 step 18), replacing one an earlier resolution left
     * unanswered; the customer rates on it, once ({@link ChatCardActions}).
     */
    private void askForRating(Conversation c) {
        for (ChatMessage open : messages.openCardsIn(c.id(), CardKind.CSAT_SURVEY)) {
            cards.update(open.id(), CardState.SUPERSEDED, null, Actor.system(), null, null);
        }
        com.fasterxml.jackson.databind.node.ObjectNode payload = com.fasterxml.jackson.databind.node.JsonNodeFactory
                .instance.objectNode().put("conversationId", c.id().toString()).put("scale", 5);
        cards.postInto(c, null, CardKind.CSAT_SURVEY, payload, "Anh/chị hài lòng với hỗ trợ lần này chứ?",
                Actor.system());
    }

    /**
     * BR-06: an account number reaches the customer only on the system's transfer card. A reply that spells out the
     * company's own account is refused - the agent sends the card instead
     * ({@code POST .../cards/transfer-details}), which carries the right account, amount and content.
     */
    private void refuseTypedAccount(String text) {
        if (text == null) {
            return;
        }
        String digits = text.replaceAll("[\\s.-]", "");
        payments.companyBankAccount().map(account -> account.accountNumber().replaceAll("\\s", ""))
                .filter(account -> account.length() >= 6 && digits.contains(account))
                .ifPresent(account -> {
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Send the transfer details card instead"
                            + " of typing the account number (16 BR-06)").localized("refusal.chat.transferCardOnly");
                });
    }

    private ConversationWriter.Posted reply(Conversation c, Actor staff, String text, String clientMessageId,
                                            UUID contextId, ChatDeals.Thread thread) {
        refuseTypedAccount(text);
        UUID about = requireContext(c, contextId);
        return writer.post(c, staff, clientMessageId, text,
                conversation -> conversation.acceptAgentMessage(staff, clock.instant()),
                seq -> thread.place(ChatMessage.text(Identifiers.newId(), c.id(), seq, staff, text,
                        CustomerChatService.blankToNull(clientMessageId), about, clock.instant())));
    }

    /** A context id named by a message must be one of this conversation's. */
    private UUID requireContext(Conversation c, UUID contextId) {
        if (contextId == null) {
            return null;
        }
        return conversations.findContext(c.id(), contextId).map(ConversationContext::id)
                .orElseThrow(() -> new BusinessException(ErrorCode.CHAT_CONTEXT_NOT_FOUND));
    }

    /** The staff a note mentions: existing accounts, none of them a customer's portal account. */
    private Set<UUID> mentioned(List<UUID> mentions) {
        if (mentions == null || mentions.isEmpty()) {
            return Set.of();
        }
        Set<UUID> named = new LinkedHashSet<>(mentions);
        named.remove(null);
        if (named.size() > MAX_MENTIONS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A note mentions at most " + MAX_MENTIONS).localized("refusal.chat.mentionsMax", MAX_MENTIONS);
        }
        Map<UUID, String> known = agents.names(named);
        for (UUID id : named) {
            if (!known.containsKey(id) || customers.findByUserId(id).isPresent()) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Only staff are mentioned in a note").localized("refusal.chat.mentionStaffOnly");
            }
        }
        return Set.copyOf(named);
    }

}
