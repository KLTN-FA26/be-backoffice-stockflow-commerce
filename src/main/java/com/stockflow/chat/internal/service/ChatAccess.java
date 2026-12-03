package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.chat.internal.domain.ReadScope;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.ResponsibleKind;
import com.stockflow.customer.api.ResponsibleSales;
import com.stockflow.customer.api.SalesOwnership;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.identity.api.SalesStaff;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Who may read a conversation on the staff side (role screens §C-C; QUYET-DINH A1-A6) - the one rule every staff read
 * asks, over REST, over the socket and for the assistant:
 *
 * <ul>
 *   <li>a chat supervisor ({@code chat-supervision:READ}: the Sales Manager, the administrator) reads every one;</li>
 *   <li>whoever may act for the conversation's customer today reads all of that customer's, ended ones included
 *       ({@link SalesOwnership#mayActFor}: the owner, the owner's cover in force, a holder of
 *       {@code customer-sales-owners:UPDATE}, and every salesperson while the customer has no working owner - a
 *       customer nobody looks after is the whole team's until someone takes it, A3);</li>
 *   <li>the agent a conversation is assigned to reads it while it is open, whoever owns the customer (A1): answering is
 *       the assignee's, and nobody is asked to answer what they cannot read. A colleague handed a conversation, or a
 *       cover whose cover ended with conversations still open (F9: those do not move back), reads those until they
 *       end - and no more.</li>
 *   <li>whoever reads the conversation a merged one went into reads the merged one too (CHAT-HOP-DONG D7): its
 *       messages stayed where they were, and the target's history is read through it.</li>
 * </ul>
 *
 * <p>The person asked an internal question (D4) reads the question, never the conversation: being asked grants no
 * read here (16 §2, decided 2026-11-29).</p>
 *
 * <p>Anyone else - another salesperson, a former owner, a cover past its last day - is answered
 * {@code CHAT_CONVERSATION_NOT_FOUND} (404), exactly as for an id that does not exist (A2): a refusal that named the
 * owner would tell a salesperson which customers write to the company and who looks after them.</p>
 *
 * <p>Nothing is cached. Ownership and covers are asked of {@code customer :: api} on every request, so a reassignment
 * or the end of a cover takes effect on the next request (A5) - a cached answer would let a former owner keep reading.
 * A list asks once per request, as a set ({@link #scopeOf}, through {@link SalesReach}); a single conversation asks
 * the one-customer rule. {@code SalesReach} is pinned to answer exactly what {@code mayActFor} answers, so a list never
 * shows a row its detail then refuses.</p>
 *
 * <p>Only permissions are read, never role names: a role given {@code chat-supervision:READ} in the matrix reads every
 * conversation the next request.</p>
 */
@Component
public class ChatAccess {

    private static final String READS_CONVERSATIONS = ChatCallers.CONVERSATIONS + ":" + Action.READ.name();
    private static final String SUPERVISES = ChatCallers.SUPERVISION + ":" + Action.READ.name();

    private final ConversationRepository conversations;
    private final SalesOwnership ownership;
    private final SalesReach reach;
    private final ResponsibleSales responsible;
    private final SalesStaff salesStaff;
    private final Clock clock;

    public ChatAccess(ConversationRepository conversations, SalesOwnership ownership, SalesReach reach,
                      ResponsibleSales responsible, SalesStaff salesStaff, Clock clock) {
        this.conversations = conversations;
        this.ownership = ownership;
        this.reach = reach;
        this.responsible = responsible;
        this.salesStaff = salesStaff;
        this.clock = clock;
    }

    /** Whether {@code user}, a back-office caller, may read {@code c} (the class's rule). */
    public boolean mayRead(CurrentUser user, Conversation c) {
        if (user == null || user.userId() == null || c == null) {
            return false;
        }
        return user.can(ChatCallers.SUPERVISION, Action.READ) || openAssignee(user.userId(), c)
                || ownership.mayActFor(user.userId(), c.customerId(), today())
                || (c.mergedIntoId() != null && conversations.findById(c.mergedIntoId())
                        .map(target -> mayRead(user, target)).orElse(false));
    }

    /**
     * The conversation, when {@code user} may read it.
     *
     * @throws BusinessException {@code CHAT_CONVERSATION_NOT_FOUND} when there is none, or the caller may not read it -
     *                           one answer for both
     */
    public Conversation requireReadable(CurrentUser user, UUID conversationId) {
        Conversation c = conversations.findById(conversationId).orElseThrow(ChatAccess::notFound);
        requireReadable(user, c);
        return c;
    }

    /**
     * {@link #requireReadable(CurrentUser, UUID)} for a conversation already read - under its row lock, for a write,
     * so the customer and identity reads happen after the lock (the chat's lock order).
     */
    public void requireReadable(CurrentUser user, Conversation c) {
        if (!mayRead(user, c)) {
            throw notFound();
        }
    }

    /**
     * The customer-level read of the chat's side panels - the customer beside a conversation, the documents to attach
     * (CHAT-HOP-DONG D12.6, D13; the review of 2026-12-03): a chat supervisor, or whoever may act for the customer today
     * ({@link SalesOwnership#mayActFor}: the owner, the cover in force, a manager of owners, every salesperson while
     * the customer has no working owner). Anyone else - another salesperson - is told the customer does not exist, as
     * for an unknown id: the panels are no side door into another salesperson's customers.
     *
     * @throws BusinessException {@code CUSTOMER_NOT_FOUND}
     */
    public void requireCustomerReadable(CurrentUser user, UUID customerId) {
        if (customerId == null || user == null || user.userId() == null
                || !(user.can(ChatCallers.SUPERVISION, Action.READ)
                || ownership.mayActFor(user.userId(), customerId, today()))) {
            throw new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND);
        }
    }

    /**
     * What a staff list may show {@code user} (the class's rule as a set): everything for a chat supervisor or a
     * manager who acts for every customer; otherwise the customers they act for today and the open conversations
     * assigned to them. Worked out afresh for every request.
     */
    public ReadScope scopeOf(CurrentUser user) {
        if (user.can(ChatCallers.SUPERVISION, Action.READ)) {
            return ReadScope.all();
        }
        SalesReach.Reach acting = reach.reachOf(user.userId(), today());
        if (acting.everyCustomer()) {
            return ReadScope.all();
        }
        return ReadScope.of(acting.actingFor(), user.userId());
    }

    /**
     * The customers {@code user} answers for today - owned, or covered for their owner (QUYET-DINH B4: "của tôi"); not
     * those nobody owns, which anyone may pick up. A manager gets the customers they own or cover too, if they also
     * work as a salesperson, and none otherwise (review BN-3). Worked out afresh, never cached.
     */
    public Set<UUID> answersFor(CurrentUser user) {
        return reach.reachOf(user.userId(), today()).responsible();
    }

    /**
     * Whether staff member {@code userId} - not the caller - may read {@code c}: the class's rule asked of the role
     * matrix for that account, plus {@code chat-conversations:READ} itself, which the caller's endpoint guard checks
     * for the caller but nobody checks for someone the caller names. For the colleagues a note mentions (A4) and the
     * mention picker. A few statements per person.
     */
    public boolean mayReadAs(UUID userId, Conversation c) {
        if (userId == null || !salesStaff.holdsPermission(userId, READS_CONVERSATIONS)) {
            return false;
        }
        return openAssignee(userId, c) || salesStaff.holdsPermission(userId, SUPERVISES)
                || ownership.mayActFor(userId, c.customerId(), today())
                || (c.mergedIntoId() != null && conversations.findById(c.mergedIntoId())
                        .map(target -> mayReadAs(userId, target)).orElse(false));
    }

    /**
     * Refuses a note that mentions anyone who may not read the conversation (A4: a mention never grants a read - the
     * way to bring a colleague in is to hand the conversation over).
     *
     * @throws BusinessException {@code CHAT_MENTION_NOT_READER} (409), {@code details.userIds} naming them all
     */
    public void requireReaders(Conversation c, Collection<UUID> mentioned) {
        List<UUID> refused = new ArrayList<>();
        for (UUID id : mentioned) {
            if (!mayReadAs(id, c)) {
                refused.add(id);
            }
        }
        if (!refused.isEmpty()) {
            throw new BusinessException(ErrorCode.CHAT_MENTION_NOT_READER,
                    ErrorCode.CHAT_MENTION_NOT_READER.defaultMessage(), List.of(), Map.of("userIds", refused));
        }
    }

    /**
     * Who is pushed the conversation's full staff row on their own queue ({@code /user/queue/chat}) when it changes:
     * the agent it is assigned to, the customer's working owner and the cover in force today
     * ({@link ResponsibleSales}) - readers all. Nobody for a customer with no working owner: every salesperson reads
     * those, so they are told on the shared queue topic without content and fetch what they may read. The agent of an
     * ended conversation is told only while they still read it (an owner's ended conversations stay with the old agent
     * when the customer moves on).
     */
    public Set<UUID> rowRecipients(Conversation c) {
        Set<UUID> to = new LinkedHashSet<>();
        LocalDate today = today();
        responsible.responsibleFor(c.customerId(), today).filter(r -> r.kind() != ResponsibleKind.MANAGERS)
                .ifPresent(r -> {
                    to.add(r.ownerId());
                    to.add(r.actingUserId());
                });
        to.remove(null);
        UUID agent = c.assignedAgentId();
        if (agent != null && !to.contains(agent)
                && (openAssignee(agent, c) || ownership.mayActFor(agent, c.customerId(), today))) {
            to.add(agent);
        }
        return to;
    }

    /**
     * {@link #rowRecipients} of the conversation as it is now, read afresh in a read-only transaction of its own: for a
     * push after a commit, when the committed transaction's resources are still bound to the thread (review finding
     * T-3). Empty for a conversation that is gone.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Set<UUID> rowRecipientsNow(UUID conversationId) {
        return conversations.findById(conversationId).map(this::rowRecipients).orElse(Set.of());
    }

    /**
     * Those of {@code people} who read the conversation as it is now ({@link #mayReadAs}), read afresh in a read-only
     * transaction of its own: for a push after a commit (the colleagues a note mentions). Empty for a conversation
     * that is gone.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Set<UUID> readersNow(UUID conversationId, Collection<UUID> people) {
        return conversations.findById(conversationId)
                .map(c -> people.stream().filter(id -> mayReadAs(id, c)).collect(
                        java.util.stream.Collectors.toCollection(LinkedHashSet::new)))
                .map(Set::copyOf).orElse(Set.of());
    }

    /** The business day ownership and covers are judged on. */
    LocalDate today() {
        return BusinessCalendar.date(clock.instant());
    }

    private static boolean openAssignee(UUID userId, Conversation c) {
        return userId.equals(c.assignedAgentId()) && !c.status().isEnded();
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.CHAT_CONVERSATION_NOT_FOUND);
    }
}
