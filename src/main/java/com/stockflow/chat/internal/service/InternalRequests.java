package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationContext;
import com.stockflow.chat.internal.domain.ConversationEventType;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.chat.internal.domain.ConversationStatus;
import com.stockflow.chat.internal.domain.InternalRequest;
import com.stockflow.chat.internal.domain.InternalRequestRepository;
import com.stockflow.chat.internal.domain.InternalRequestSide;
import com.stockflow.chat.internal.domain.InternalRequestStatus;
import com.stockflow.chat.internal.domain.Slice;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.identity.api.SalesStaff;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Internal questions (CHAT-HOP-DONG D4): "Chờ bộ phận khác" names the colleague the conversation waits for, tells them,
 * and comes back when they answer.
 *
 * <p><b>Two sides.</b> The conversation's side - asking, listing a conversation's questions, withdrawing - is the
 * staff's of that conversation: {@link ChatCallers#staff} first, then {@link ChatAccess} (a conversation the caller may
 * not read is {@code CHAT_CONVERSATION_NOT_FOUND}), then the rule of the write (who steers it: its agent or a
 * supervisor). The question's side - the person asked reads and answers it on its own page - never reads the
 * conversation: accounting, the warehouse manager and production coordination do not read conversations (16 §2,
 * decided 2026-11-29), so a question is shown only to the person asked, the asker and a chat supervisor, and anyone
 * else gets {@code CHAT_INTERNAL_REQUEST_NOT_FOUND}, the answer for one that does not exist.</p>
 *
 * <p><b>Who may be asked</b> is a permission, never a role name: an active holder of
 * {@code chat-internal-requests:UPDATE} (V20270210000300), not the asker.</p>
 *
 * <p><b>Lock order</b> ({@code chat/package-info.java}): conversation {@code FOR UPDATE} → its questions
 * {@code FOR UPDATE} (by id) → messages. Answering starts from the question: read it plainly, lock its conversation,
 * then lock it; if a merge moved it to another conversation meanwhile, start again once on that one.</p>
 */
@Service
@Transactional
public class InternalRequests {

    /** The permission resource of internal questions (V20270210000300). */
    public static final String RESOURCE = "chat-internal-requests";
    /** Who may be asked, and answers. */
    static final String ANSWERS = RESOURCE + ":" + Action.UPDATE.name();

    /** An internal question to ask: whom, what, about which of the conversation's documents, and whether to wait. */
    public record Ask(UUID assigneeId, String question, UUID contextId, boolean waitOnIt) {
    }

    private final ChatCallers callers;
    private final ConversationWriter writer;
    private final ConversationRepository conversations;
    private final InternalRequestRepository requests;
    private final ChatAccess access;
    private final ChatStaffNotices notices;
    private final AgentDirectory agents;
    private final SalesStaff salesStaff;
    private final CustomerService customers;
    private final ContextResolver contexts;
    private final ChatBroadcaster broadcaster;
    private final ChatProperties properties;
    private final Clock clock;

    public InternalRequests(ChatCallers callers, ConversationWriter writer, ConversationRepository conversations,
                            InternalRequestRepository requests, ChatAccess access, ChatStaffNotices notices,
                            AgentDirectory agents, SalesStaff salesStaff, CustomerService customers,
                            ContextResolver contexts, ChatBroadcaster broadcaster, ChatProperties properties,
                            Clock clock) {
        this.callers = callers;
        this.writer = writer;
        this.conversations = conversations;
        this.requests = requests;
        this.access = access;
        this.notices = notices;
        this.agents = agents;
        this.salesStaff = salesStaff;
        this.customers = customers;
        this.contexts = contexts;
        this.broadcaster = broadcaster;
        this.properties = properties;
        this.clock = clock;
    }

    // ---- the conversation's side --------------------------------------------------------------------------------

    /**
     * Asks a colleague (D4): the question is stored, posted as an internal note ("Đã hỏi …", staff only), the person
     * asked is told (B5), and - unless {@code waitOnIt} is false - the conversation waits on it (WAITING_ON_INTERNAL).
     *
     * @throws BusinessException {@code CHAT_NOT_ASSIGNEE}; {@code CHAT_CONSULTEE_NOT_AVAILABLE};
     *                           {@code CHAT_CONVERSATION_ENDED}; {@code VALIDATION_FAILED}
     *                           ({@code refusal.chat.alreadyAsked}, {@code askSelf}, {@code questionRequired})
     */
    public InternalRequestView ask(CurrentUser user, UUID conversationId, Ask ask) {
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        InternalRequest asked = open(c, staff, ask);
        if (ask.waitOnIt()) {
            waitOn(c, staff);
        }
        return view(user, staff, asked, c);
    }

    /**
     * The core of {@link #ask} on a conversation the caller locked and may read: also the inline question of
     * {@code POST …/status} to WAITING_ON_INTERNAL.
     */
    InternalRequest open(Conversation c, Actor staff, Ask ask) {
        if (c.status().isEnded()) {
            throw new BusinessException(ErrorCode.CHAT_CONVERSATION_ENDED);
        }
        if (!c.steers(staff)) {
            throw new BusinessException(ErrorCode.CHAT_NOT_ASSIGNEE);
        }
        requests.openOfForUpdate(c.id());
        UUID assignee = ask.assigneeId();
        if (assignee == null || assignee.equals(staff.userId())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Ask a colleague, not yourself")
                    .localized("refusal.chat.askSelf");
        }
        if (!answersQuestions(assignee)) {
            throw new BusinessException(ErrorCode.CHAT_CONSULTEE_NOT_AVAILABLE);
        }
        if (requests.hasOpen(c.id(), assignee)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "This colleague already has an open question here").localized("refusal.chat.alreadyAsked");
        }
        UUID context = requireContext(c, ask.contextId());
        Instant now = clock.instant();
        // Validated before anything is written: a refused question posts no note.
        InternalRequest draft = InternalRequest.ask(Identifiers.newId(), c.id(), staff.userId(), assignee, context,
                ask.question(), null, now);
        String name = Objects.requireNonNullElse(agents.names(List.of(assignee)).get(assignee), "?");
        String text = "Đã hỏi " + name + ": " + draft.question();
        String body = text.length() > ChatMessage.MAX_BODY ? text.substring(0, ChatMessage.MAX_BODY) : text;
        ConversationWriter.Posted note = writer.post(c, staff, null, body,
                conversation -> conversation.acceptInternalNote(staff, now),
                seq -> ChatMessage.internalNote(Identifiers.newId(), c.id(), seq, staff, body, Set.of(), null, context,
                        now));
        InternalRequest asked = requests.save(InternalRequest.ask(draft.id(), c.id(), staff.userId(), assignee,
                context, draft.question(), note.message().id(), now));
        c.logMessageAction(ConversationEventType.INTERNAL_REQUEST_OPENED, staff, note.message().id(), context, null,
                "{\"request\":\"" + asked.id() + "\",\"assignee\":\"" + assignee + "\"}", now);
        conversations.append(c.pullLog());
        notices.asked(asked, c);
        pushed(asked);
        return asked;
    }

    /**
     * The conversation waits on its open questions (D4): WAITING_ON_INTERNAL, through ACTIVE from ASSIGNED, REOPENED or
     * WAITING_ON_CUSTOMER (two stored moves: the database judges one at a time). Already waiting: nothing to do. An
     * escalated conversation stays the supervisor's (the question is added, the status kept); one nobody has cannot
     * wait on anyone.
     */
    void waitOn(Conversation c, Actor staff) {
        ConversationStatus status = c.status();
        if (status == ConversationStatus.WAITING_ON_INTERNAL || status == ConversationStatus.ESCALATED
                || c.assignedAgentId() == null) {
            return;
        }
        UUID agent = c.assignedAgentId();
        Instant now = clock.instant();
        if (status != ConversationStatus.ACTIVE) {
            c.changeStatus(staff, ConversationStatus.ACTIVE, null, now, properties.reopenWindow());
            writer.persist(c);
        }
        c.changeStatus(staff, ConversationStatus.WAITING_ON_INTERNAL, null, null, now, properties.reopenWindow(),
                requests.hasOpen(c.id()));
        writer.save(c, agent, staff.userId());
    }

    /** A conversation's questions, the newest first (16 BR-01: who asked whom what). */
    @Transactional(readOnly = true)
    public List<InternalRequestView> ofConversation(CurrentUser user, UUID conversationId) {
        Actor staff = callers.staff(user);
        Conversation c = access.requireReadable(user, conversationId);
        return views(user, staff, requests.ofConversation(c.id()), Map.of(c.id(), c));
    }

    /**
     * Withdraws a question nobody needs answered any more (D4): the asker, the agent of the conversation or a
     * supervisor. The person asked is told (B7); the conversation leaves WAITING_ON_INTERNAL when no question is left
     * open.
     *
     * @throws BusinessException {@code CHAT_INTERNAL_REQUEST_NOT_FOUND}; {@code CHAT_INTERNAL_REQUEST_CLOSED};
     *                           {@code CHAT_NOT_ASSIGNEE}
     */
    public InternalRequestView withdraw(CurrentUser user, UUID conversationId, UUID requestId) {
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        InternalRequest r = requests.findByIdForUpdate(requestId).filter(found -> found.conversationId().equals(c.id()))
                .orElseThrow(() -> new BusinessException(ErrorCode.CHAT_INTERNAL_REQUEST_NOT_FOUND));
        if (!r.isOpen()) {
            throw new BusinessException(ErrorCode.CHAT_INTERNAL_REQUEST_CLOSED);
        }
        if (!staff.userId().equals(r.askedBy()) && !c.steers(staff)) {
            throw new BusinessException(ErrorCode.CHAT_NOT_ASSIGNEE);
        }
        InternalRequest withdrawn = close(c, r, staff, InternalRequest.WithdrawReason.BY_STAFF);
        leaveWaitingIfDone(c);
        return view(user, staff, withdrawn, c);
    }

    /**
     * The conversation ends (resolved): its open questions are withdrawn ({@code CONVERSATION_ENDED}) and the people
     * asked told (D4). Called under the conversation's lock.
     */
    void withdrawOnEnd(Conversation c, Actor by) {
        for (InternalRequest open : requests.openOfForUpdate(c.id())) {
            close(c, open, by, InternalRequest.WithdrawReason.CONVERSATION_ENDED);
        }
    }

    /**
     * The merge of {@code source} cannot carry {@code request} along (D7 step 5): its person already has an open
     * question in the target. Withdrawn ({@code MERGED}) and the person told (B7). Called under both conversations'
     * locks, with the source's open questions locked.
     */
    void withdrawForMerge(Conversation source, InternalRequest request, Actor by) {
        close(source, request, by, InternalRequest.WithdrawReason.MERGED);
    }

    // ---- the question's side ------------------------------------------------------------------------------------

    /**
     * The caller's questions: asked of them, by them or either ({@code side}), of a status or any, the one changed last
     * first. Back
     * office only; nothing of any conversation but the question.
     */
    @Transactional(readOnly = true)
    public PageResponse<InternalRequestView> mine(CurrentUser user, InternalRequestSide side, InternalRequestStatus status,
                                                  int page, Integer size) {
        ScopeGuards.requireBackOffice(user);
        Actor staff = callers.staff(user);
        int pageSize = properties.pageSize(size, 20);
        int number = Math.max(0, page);
        Slice<InternalRequest> slice = requests.of(user.userId(), side, status, number, pageSize);
        Map<UUID, Conversation> byId = new java.util.HashMap<>();
        conversations.findAllById(slice.items().stream().map(InternalRequest::conversationId).toList())
                .forEach(c -> byId.put(c.id(), c));
        return PageResponse.of(views(user, staff, slice.items(), byId), number, pageSize, slice.total());
    }

    /**
     * One question, for the person asked, or for the asker or a chat supervisor while they read its conversation (the
     * question and its answer are the conversation's content); anyone else gets
     * {@code CHAT_INTERNAL_REQUEST_NOT_FOUND}, as for none.
     */
    @Transactional(readOnly = true)
    public InternalRequestView get(CurrentUser user, UUID requestId) {
        Actor staff = callers.staff(user);
        InternalRequest r = visible(user, requests.findById(requestId).orElse(null));
        return view(user, staff, r, conversations.findById(r.conversationId()).orElseThrow());
    }

    /**
     * The person asked answers (D4): the answer is stored and posted into the conversation as an internal note they
     * wrote - without their reading the conversation - the asker is told (B6), and the conversation goes back to
     * ACTIVE when no other question is open.
     *
     * @throws BusinessException {@code CHAT_INTERNAL_REQUEST_NOT_FOUND}; {@code CHAT_INTERNAL_REQUEST_CLOSED};
     *                           {@code CHAT_NOT_ASSIGNEE} ({@code refusal.chat.notAskedOfYou}); {@code VALIDATION_FAILED}
     */
    public InternalRequestView answer(CurrentUser user, UUID requestId, String text) {
        Actor staff = callers.staff(user);
        InternalRequest seen = visible(user, requests.findById(requestId).orElse(null));
        Conversation c = writer.lock(seen.conversationId());
        InternalRequest r = requests.findByIdForUpdate(requestId).orElseThrow();
        if (!r.conversationId().equals(c.id())) {
            // Merged away between the plain read and the lock (D7): its conversation is the target now.
            c = writer.lock(r.conversationId());
            r = requests.findByIdForUpdate(requestId).orElseThrow();
        }
        if (!r.isOpen()) {
            throw new BusinessException(ErrorCode.CHAT_INTERNAL_REQUEST_CLOSED);
        }
        if (!staff.userId().equals(r.assigneeId())) {
            throw new BusinessException(ErrorCode.CHAT_NOT_ASSIGNEE, "This question was not asked of you")
                    .localized("refusal.chat.notAskedOfYou");
        }
        Instant now = clock.instant();
        Conversation locked = c;
        InternalRequest open = r;
        // Validated before the note is written: an empty answer posts nothing.
        requireAnswerText(text);
        String said = text.strip();
        ConversationWriter.Posted note = writer.post(locked, staff, null, said,
                conversation -> conversation.acceptInternalNote(staff, now),
                seq -> ChatMessage.internalNote(Identifiers.newId(), locked.id(), seq, staff, said, Set.of(), null,
                        open.contextId(), now));
        open.answer(staff.userId(), said, note.message().id(), now);
        InternalRequest answered = requests.save(open);
        locked.logMessageAction(ConversationEventType.INTERNAL_REQUEST_ANSWERED, staff, note.message().id(),
                answered.contextId(), null, "{\"request\":\"" + answered.id() + "\"}", now);
        conversations.append(locked.pullLog());
        notices.answered(answered, locked);
        pushed(answered);
        leaveWaitingIfDone(locked);
        return view(user, staff, answered, locked);
    }

    /**
     * Whether {@code userId} may be asked (D4): an active account one of whose roles grants
     * {@code chat-internal-requests:UPDATE} - the warehouse manager included, whose role is scoped to warehouses (a
     * holders' list of the notification recipients would leave them out).
     */
    public boolean answersQuestions(UUID userId) {
        return userId != null && salesStaff.holdsPermission(userId, ANSWERS);
    }

    /** {@link #answersQuestions} of many people at once: those of {@code userIds} who may be asked. One statement. */
    public Set<UUID> answeringAmong(java.util.Collection<UUID> userIds) {
        return salesStaff.holdingPermission(userIds, ANSWERS);
    }

    /** Whether the conversation has an open question (D4). */
    @Transactional(readOnly = true)
    public boolean hasOpen(UUID conversationId) {
        return requests.hasOpen(conversationId);
    }

    /** How many questions are open for the caller: the inbox counts (D12.7). */
    @Transactional(readOnly = true)
    public long openAssignedTo(UUID userId) {
        return requests.openAssignedTo(userId);
    }

    // ---- shared ------------------------------------------------------------------------------------------------

    private InternalRequest close(Conversation c, InternalRequest r, Actor by, InternalRequest.WithdrawReason why) {
        Instant now = clock.instant();
        r.withdraw(by.userId(), why, now);
        InternalRequest withdrawn = requests.save(r);
        c.logMessageAction(ConversationEventType.INTERNAL_REQUEST_WITHDRAWN, by, null, withdrawn.contextId(), null,
                "{\"request\":\"" + withdrawn.id() + "\",\"reason\":\"" + why.name() + "\"}", now);
        conversations.append(c.pullLog());
        notices.withdrawn(withdrawn, c);
        pushed(withdrawn);
        return withdrawn;
    }

    /** The last open question closed: a conversation waiting on it is ACTIVE again (D4). */
    private void leaveWaitingIfDone(Conversation c) {
        if (!requests.hasOpen(c.id()) && c.internalRequestsClosed(clock.instant())) {
            writer.save(c, c.assignedAgentId());
        }
    }

    /**
     * The question, when {@code user} may see it: the person asked always (it was put to them, the conversation never
     * is); the asker or a chat supervisor only while they read the conversation - an asker who lost the customer
     * reads no more of it here than there (the review of 2026-12-03).
     */
    private InternalRequest visible(CurrentUser user, InternalRequest r) {
        if (r == null) {
            throw new BusinessException(ErrorCode.CHAT_INTERNAL_REQUEST_NOT_FOUND);
        }
        if (user.userId().equals(r.assigneeId())) {
            return r;
        }
        boolean concerned = user.userId().equals(r.askedBy()) || user.can(ChatCallers.SUPERVISION, Action.READ);
        if (!concerned || !conversations.findById(r.conversationId()).map(c -> access.mayRead(user, c))
                .orElse(false)) {
            throw new BusinessException(ErrorCode.CHAT_INTERNAL_REQUEST_NOT_FOUND);
        }
        return r;
    }

    private static void requireAnswerText(String text) {
        String said = text == null ? "" : text.strip();
        if (said.isEmpty() || said.length() > InternalRequest.MAX_ANSWER) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Write the answer")
                    .localized("refusal.chat.answerRequired", InternalRequest.MAX_ANSWER);
        }
    }

    private UUID requireContext(Conversation c, UUID contextId) {
        if (contextId == null) {
            return null;
        }
        return conversations.findContext(c.id(), contextId).map(ConversationContext::id)
                .orElseThrow(() -> new BusinessException(ErrorCode.CHAT_CONTEXT_NOT_FOUND));
    }

    /** {@code internal-request.updated} to the asker and the person asked, after the commit: ids and status only. */
    private void pushed(InternalRequest r) {
        ChatEvent event = new ChatEvent(ChatEvent.INTERNAL_REQUEST_UPDATED, r.conversationId(),
                Map.of("requestId", r.id(), "status", r.status().name()), clock.instant());
        broadcaster.toUser(r.askedBy(), event);
        broadcaster.toUser(r.assigneeId(), event);
    }

    InternalRequestView view(CurrentUser user, Actor staff, InternalRequest r, Conversation c) {
        return views(user, staff, List.of(r), c == null ? Map.of() : Map.of(c.id(), c)).get(0);
    }

    /**
     * The views of a page of questions, a fixed handful of statements whatever its size (the review of 2026-12-03):
     * the people's names in one, the customers' codes and names in one, the conversations' contexts in one, and whether
     * the caller reads each conversation from one read scope ({@link ChatAccess#scopeOf}) - the rule the conversation
     * lists use. A document's label is read once per distinct document. A question the caller was not asked, of a
     * conversation they no longer read, shows neither the question nor the answer: those are the conversation's.
     */
    List<InternalRequestView> views(CurrentUser user, Actor staff, List<InternalRequest> page,
                                    Map<UUID, Conversation> byId) {
        if (page.isEmpty()) {
            return List.of();
        }
        Set<UUID> people = new java.util.HashSet<>();
        page.forEach(r -> {
            people.add(r.askedBy());
            people.add(r.assigneeId());
        });
        Map<UUID, String> names = agents.names(people);
        Map<UUID, com.stockflow.customer.api.CustomerLabel> labels = customers.labels(byId.values().stream()
                .map(Conversation::customerId).collect(java.util.stream.Collectors.toSet()));
        Map<UUID, ConversationContext> contextById = new java.util.HashMap<>();
        conversations.contextsOf(byId.keySet()).values().forEach(list -> list.forEach(x -> contextById.put(x.id(), x)));
        Map<com.stockflow.chat.internal.domain.ContextRef, String> documentLabels = new java.util.HashMap<>();
        com.stockflow.chat.internal.domain.ReadScope scope = access.scopeOf(user);
        return page.stream().map(r -> {
            Conversation c = byId.get(r.conversationId());
            com.stockflow.customer.api.CustomerLabel label = c == null ? null : labels.get(c.customerId());
            ConversationContext x = r.contextId() == null ? null : contextById.get(r.contextId());
            InternalRequestView.Context context = x == null ? null : new InternalRequestView.Context(x.ref().kind(),
                    x.ref().id(), documentLabels.computeIfAbsent(x.ref(), ref -> contexts.find(ref, false)
                    .map(ContextResolver.Resolved::label).orElse(null)));
            boolean reads = c != null && reads(scope, c);
            boolean mine = staff.userId().equals(r.assigneeId());
            boolean shown = mine || reads;
            boolean open = r.isOpen();
            return new InternalRequestView(r.id(), r.conversationId(), c == null ? null : c.customerId(),
                    label == null ? null : label.code(), label == null ? null : label.name(), context,
                    new InternalRequestView.Person(r.askedBy(), names.get(r.askedBy())),
                    new InternalRequestView.Person(r.assigneeId(), names.get(r.assigneeId())),
                    shown ? r.question() : null, r.status(), r.askedAt(), shown ? r.answer() : null, r.answeredAt(),
                    r.withdrawnAt(), r.withdrawnReason(), open && mine,
                    open && c != null && reads && (staff.userId().equals(r.askedBy()) || c.steers(staff)), reads);
        }).toList();
    }

    /** {@link ChatAccess#mayRead} as the read scope states it, for a page at once. */
    private static boolean reads(com.stockflow.chat.internal.domain.ReadScope scope, Conversation c) {
        return scope.everything() || scope.customerIds().contains(c.customerId())
                || (scope.readerId().equals(c.assignedAgentId()) && !c.status().isEnded());
    }
}
