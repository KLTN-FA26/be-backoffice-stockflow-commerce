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
    private final Clock clock;

    public StaffChatService(ChatCallers callers, ConversationRepository conversations, ConversationWriter writer,
                            ChatReading reading, ContextResolver contexts, AgentDirectory agents,
                            ChatPresence presence, ChatViews views, CustomerService customers,
                            ChatBroadcaster broadcaster, ChatProperties properties, ChatCards cards,
                            ChatMessageRepository messages, CannedResponses canned, PaymentService payments,
                            ChatOwnership ownership, ChatAccess access, SalesStaff salesStaff, Clock clock) {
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
     *                   cover today - with a message from the customer they have not read
     *                   ({@link InboxFilter.AwaitingReply}): "Khách đang chờ trả lời"
     */
    public record InboxQuery(Set<ConversationStatus> statuses, boolean mine, boolean unassigned, boolean overdue,
                             UUID customerId, ContextRef about, boolean unread, boolean awaitingReply, int page,
                             Integer size) {

        /** Without {@code awaitingReply}. */
        public InboxQuery(Set<ConversationStatus> statuses, boolean mine, boolean unassigned, boolean overdue,
                          UUID customerId, ContextRef about, boolean unread, int page, Integer size) {
            this(statuses, mine, unassigned, overdue, customerId, about, unread, false, page, size);
        }
    }

    /**
     * The queue, of the conversations the caller may read ({@link ChatAccess#scopeOf}): the overdue first (a late
     * first answer or resolution, BR-09), then the most recently active.
     */
    @Transactional(readOnly = true)
    public PageResponse<ChatConversationView> inbox(CurrentUser user, InboxQuery query) {
        Actor staff = callers.staff(user);
        int size = properties.pageSize(query.size(), 20);
        int page = Math.max(0, query.page());
        Slice<Conversation> slice = conversations.inbox(new InboxFilter(query.statuses(),
                query.mine() ? user.userId() : null, query.unassigned(), query.overdue(), query.customerId(),
                query.about(), access.scopeOf(user), query.unread() ? user.userId() : null,
                query.awaitingReply() ? new InboxFilter.AwaitingReply(user.userId(), access.answersFor(user)) : null),
                clock.instant(), page, size);
        return PageResponse.of(views.rows(slice.items(), user.userId(), staff), page, size, slice.total());
    }

    /**
     * Staff open a conversation with a customer themselves (16 §4.1 step 1), about a document of that customer
     * (BR-02). Strict mode (16 BR-12, sales-owner plan BR-S12): the customer's owner, their cover today, a manager or a
     * chat supervisor - anyone when the customer has no active owner; another salesperson is refused
     * {@code CUSTOMER_OWNED_BY_OTHER_SALES}. The owner or cover who opens it has it; opened by a manager it goes to
     * whoever acts for the customer, one customer one contact ({@link ChatOwnership#agentForOpening}).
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
        Conversation c = writer.open(customerId, subject, staff, resolved, assignTo, null);
        if (text != null && !text.isBlank()) {
            reply(c, staff, text, clientMessageId, null);
        }
        return views.detail(c, user.userId(), staff);
    }

    @Transactional(readOnly = true)
    public ChatConversationView get(CurrentUser user, UUID conversationId) {
        Actor staff = callers.staff(user);
        return views.detail(access.requireReadable(user, conversationId), user.userId(), staff);
    }

    /** Messages for the staff: internal notes included. */
    @Transactional(readOnly = true)
    public ChatMessagePage messages(CurrentUser user, UUID conversationId, Long before, Long since, Integer limit) {
        callers.staff(user);
        return reading.page(access.requireReadable(user, conversationId), Audience.STAFF, before, since, limit);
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
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        String said = text;
        if (cannedResponseId != null) {
            user.require(ChatCallers.CANNED_RESPONSES, com.stockflow.common.security.Action.READ);
            said = canned.render(staff, cannedResponseId, c);
        }
        return views.message(reply(c, staff, said, clientMessageId, contextId).message());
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
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        Set<UUID> named = mentioned(mentions);
        access.requireReaders(c, named);
        UUID about = requireContext(c, contextId);
        ConversationWriter.Posted posted = writer.post(c, staff, clientMessageId, text,
                conversation -> conversation.acceptInternalNote(staff, clock.instant()),
                seq -> ChatMessage.internalNote(Identifiers.newId(), c.id(), seq, staff, text, named,
                        CustomerChatService.blankToNull(clientMessageId), about, clock.instant()));
        ChatMessageView view = views.message(posted.message());
        if (!posted.replayed()) {
            c.logMessageAction(ConversationEventType.INTERNAL_NOTE, staff, posted.message().id(), about, null,
                    named.isEmpty() ? null : "{\"mentions\":" + named.stream().map(id -> "\"" + id + "\"").toList()
                            + "}", clock.instant());
            conversations.append(c.pullLog());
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
     * <p>A conversation the caller may not read answers {@code CHAT_CONVERSATION_NOT_FOUND} when it is someone's
     * already - the caller's own included: the agent left on an ended conversation of a customer they no longer act for
     * does not read it, and "taking" it again must not hand them its detail - and when it is closed. Only a
     * conversation waiting for someone keeps the 409 of case 18 (role screens §C-C C-4 keeps that rule), which is the
     * one answer a queue's conversation can give.</p>
     */
    public ChatConversationView claim(CurrentUser user, UUID conversationId) {
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        if (c.assignedAgentId() != null || c.status() == ConversationStatus.CLOSED) {
            access.requireReadable(user, c);
        }
        UUID before = c.assignedAgentId();
        if (c.claim(staff, clock.instant())) {
            ownership.claimed(staff, c);
            writer.save(c, before);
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
        writer.save(c, before);
        return views.detail(c, user.userId(), staff);
    }

    /** A move of 16 §5 asked by the agent in charge or a supervisor: waiting, escalating (with why), resolving. */
    public ChatConversationView changeStatus(CurrentUser user, UUID conversationId, ConversationStatus target,
                                             String reason) {
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        c.changeStatus(staff, target, reason, clock.instant(), properties.reopenWindow());
        writer.save(c, c.assignedAgentId());
        if (target == ConversationStatus.RESOLVED && c.csatSubmittedAt() == null) {
            askForRating(c);
        }
        return views.detail(c, user.userId(), staff);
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
        return found.stream()
                .map(member -> {
                    List<ChatStaffView.Role> roles = member.roles().stream()
                            .map(role -> new ChatStaffView.Role(role.code(), role.name())).toList();
                    ChatStaffView.Role first = roles.isEmpty() ? null : roles.get(0);
                    return new ChatStaffView(member.userId(), member.displayName(),
                            first == null ? null : first.code(), first == null ? null : first.name(), roles);
                })
                .toList();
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
                                            UUID contextId) {
        refuseTypedAccount(text);
        UUID about = requireContext(c, contextId);
        return writer.post(c, staff, clientMessageId, text,
                conversation -> conversation.acceptAgentMessage(staff, clock.instant()),
                seq -> ChatMessage.text(Identifiers.newId(), c.id(), seq, staff, text,
                        CustomerChatService.blankToNull(clientMessageId), about, clock.instant()));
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
