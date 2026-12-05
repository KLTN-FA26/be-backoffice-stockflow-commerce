package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.Audience;
import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.CardState;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.ContextKind;
import com.stockflow.chat.internal.domain.ContextRef;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationContext;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.chat.internal.domain.ReadScope;
import com.stockflow.chat.internal.domain.Slice;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The customer's side of the chat on the portal (kltn-docs 16 §4): open a conversation from the page they are on, see
 * their conversations - the closed ones too - and the ones about a document, read and write, reopen.
 *
 * <p>The customer is always the one the sign-in belongs to ({@link ChatCallers#customer}); a conversation id of another
 * customer answers {@code CHAT_CONVERSATION_NOT_FOUND}, as one that does not exist. Every message read here is read for
 * {@link Audience#CUSTOMER}, so an internal note cannot reach this side (16 BR-07).</p>
 */
@Service
@Transactional
public class CustomerChatService {

    private final ChatCallers callers;
    private final ConversationRepository conversations;
    private final ConversationWriter writer;
    private final ChatReading reading;
    private final ContextResolver contexts;
    private final ChatViews views;
    private final ChatProperties properties;
    private final ChatMessageRepository messages;
    private final ChatCards cards;
    private final ChatCardActions actions;
    private final ChatStaffNotices notices;
    private final ChatDeals deals;

    public CustomerChatService(ChatCallers callers, ConversationRepository conversations,
                               ConversationWriter writer, ChatReading reading,
                               ContextResolver contexts, ChatViews views, ChatProperties properties,
                               ChatMessageRepository messages, ChatCards cards, ChatCardActions actions,
                               ChatStaffNotices notices, ChatDeals deals) {
        this.deals = deals;
        this.notices = notices;
        this.messages = messages;
        this.cards = cards;
        this.actions = actions;
        this.callers = callers;
        this.conversations = conversations;
        this.writer = writer;
        this.reading = reading;
        this.contexts = contexts;
        this.views = views;
        this.properties = properties;
    }

    /**
     * What the customer opens a conversation with.
     *
     * @param fresh kept for clients written before design §7.0 and ignored: the customer no longer opens a second
     *              conversation of their own (owner decision Q8, 2026-12-03) - one per project and one general
     */
    public record Open(String subject, ContextRef about, String text, String clientMessageId, boolean fresh) {

        public Open(String subject, ContextRef about, String text, String clientMessageId) {
            this(subject, about, text, clientMessageId, false);
        }
    }

    /**
     * Opens the conversation the customer writes from the page they are on (16 §4.1 step 1), as owner decision Q8 of
     * 2026-12-03 has it (design §7.0): a customer has one conversation per design project and one general one, and
     * never opens a second. About a document of a project (the project itself, a design, a quote, an order, a contract,
     * an invoice) it is that project's conversation; about nothing, or about a document of no project, the general one.
     * The open one is reused, the document attached to it; only when none is open is one opened - under
     * {@code chat-open:<customer>}, so two opens at once open one. The first message, when given, is posted into it.
     * The view says whether one was reused.
     *
     * @throws BusinessException {@code CHAT_CONTEXT_NOT_FOUND} for a document that is not the customer's (BR-02)
     */
    public ChatConversationView open(CurrentUser user, Open command) {
        ChatCallers.CustomerCaller caller = callers.customer(user);
        List<ContextResolver.Resolved> about = command.about() == null ? List.of()
                : List.of(contexts.requireOwnedBy(command.about(), caller.customerId(), true));
        UUID projectId = about.isEmpty() ? null : contexts.projectOf(about.get(0)).orElse(null);
        ConversationWriter.Scoped scoped = writer.openOfProject(caller.customerId(), projectId,
                blankToNull(command.subject()), caller.actor(), about, null, null, true);
        Conversation c = scoped.conversation();
        if (command.text() != null && !command.text().isBlank()) {
            postText(c, caller, command.text(), command.clientMessageId(), ChatDeals.Thread.NONE);
        }
        return views.detail(c, user.userId(), null).withReused(scoped.reused());
    }

    /**
     * The customer's conversations, any status: their open general conversation first, then the rest by their latest
     * activity (design §7.0); only those about a document, or of a project, when asked.
     */
    @Transactional(readOnly = true)
    public PageResponse<ChatConversationView> mine(CurrentUser user, ContextRef about, int page, Integer size) {
        return mine(user, about, null, page, size);
    }

    /** {@link #mine(CurrentUser, ContextRef, int, Integer)}, only the conversations of {@code projectId} when given. */
    @Transactional(readOnly = true)
    public PageResponse<ChatConversationView> mine(CurrentUser user, ContextRef about, UUID projectId, int page,
                                                   Integer size) {
        ChatCallers.CustomerCaller caller = callers.customer(user);
        int pageSize = properties.pageSize(size, 20);
        Slice<Conversation> slice = conversations.ofCustomer(caller.customerId(), about, projectId, ReadScope.all(),
                true, Math.max(0, page), pageSize);
        return PageResponse.of(views.rows(slice.items(), user.userId(), null), Math.max(0, page), pageSize,
                slice.total());
    }

    @Transactional(readOnly = true)
    public ChatConversationView get(CurrentUser user, UUID conversationId) {
        return views.detail(own(user, conversationId), user.userId(), null);
    }

    /** Messages for the customer only (16 BR-07); see {@link ChatReading#page}. */
    @Transactional(readOnly = true)
    public ChatMessagePage messages(CurrentUser user, UUID conversationId, Long before, Long since, Integer limit) {
        return messages(user, conversationId, before, since, limit, null);
    }

    /**
     * {@link #messages(CurrentUser, UUID, Long, Long, Integer)} of one deal or of the design topic only (chat by deal):
     * a deal of theirs they may see; null or blank for every message.
     *
     * @throws BusinessException {@code CHAT_DEAL_NOT_FOUND} for any other
     */
    @Transactional(readOnly = true)
    public ChatMessagePage messages(CurrentUser user, UUID conversationId, Long before, Long since, Integer limit,
                                    String deal) {
        Conversation c = own(user, conversationId);
        return reading.page(c, Audience.CUSTOMER, before, since, limit, deals.require(c, deal, true, false));
    }

    /**
     * A text from the customer. A conversation waiting on them is active again, a resolved or auto-closed one within its
     * window reopens (16 §5).
     *
     * @throws BusinessException {@code CHAT_CONVERSATION_ENDED} past the window: {@link #reopen} starts its sequel;
     *                           and within it when its project has another conversation open now
     *                           ({@code details.openConversationId}, {@link ConversationWriter#lockOwnToWrite})
     */
    public ChatMessageView send(CurrentUser user, UUID conversationId, String text, String clientMessageId) {
        return send(user, conversationId, text, clientMessageId, null, null);
    }

    /**
     * {@link #send(CurrentUser, UUID, String, String)} quoting {@code replyToId} - a message of the conversation the
     * customer sees - and of a deal (chat by deal, {@link ChatDeals#thread}): the quoted message's when it has one,
     * else {@code deal}, a deal of the conversation's project they may see.
     *
     * @throws BusinessException {@code CHAT_MESSAGE_NOT_FOUND}; {@code CHAT_DEAL_NOT_FOUND}
     */
    public ChatMessageView send(CurrentUser user, UUID conversationId, String text, String clientMessageId,
                                UUID replyToId, String deal) {
        ChatCallers.CustomerCaller caller = callers.customer(user);
        Conversation c = writer.lockOwnToWrite(conversationId, caller.customerId());
        boolean resolved = c.status() == com.stockflow.chat.internal.domain.ConversationStatus.RESOLVED;
        // A retry answers with what the first attempt stored even when its deal is no longer one the customer sees:
        // the dedupe first, the deal after.
        ChatDeals.Thread thread = writer.replayOf(c, caller.actor(), clientMessageId, text).isPresent()
                ? ChatDeals.Thread.NONE : deals.thread(c, Audience.CUSTOMER, replyToId, deal);
        ConversationWriter.Posted posted = postText(c, caller, text, clientMessageId, thread);
        if (resolved) {
            cards.closeSurveysUnlessResolved(c);   // audit B1: a word within the window reopened it
        }
        return views.message(posted.message(), Audience.CUSTOMER);
    }

    public ChatReadMarkerView markRead(CurrentUser user, UUID conversationId, Long seq) {
        ChatCallers.CustomerCaller caller = callers.customer(user);
        Conversation c = writer.lockOwn(conversationId, caller.customerId());
        return reading.markRead(c, caller.actor(), seq);
    }

    /**
     * The customer comes back to a conversation (16 §5). One still open is simply returned; a resolved or auto-closed
     * one within its window is REOPENED, and the agent it lands with is told (D10 B12); a closed one, or one past its
     * window, gets a new conversation that continues it - about the same documents (those still the customer's) - and
     * that new one is returned. A merged one returns the conversation it went into (D7), never a continuation. An ended
     * one whose project (or the general scope) has another conversation open now returns that one: a project has one
     * open conversation (design §7.0), and the customer is taken to it rather than given a second.
     */
    public ChatConversationView reopen(CurrentUser user, UUID conversationId) {
        ChatCallers.CustomerCaller caller = callers.customer(user);
        // Lock order: chat-open:<customer> before the row, as any open (chat/package-info.java).
        conversations.lockOpening(caller.customerId());
        Conversation c = writer.lockOwn(conversationId, caller.customerId());
        if (c.mergedIntoId() != null) {
            return views.detail(own(user, c.mergedIntoId()), user.userId(), null);
        }
        if (c.status().isEnded()) {
            Optional<Conversation> open = writer.openElsewhere(c);
            if (open.isPresent()) {
                return views.detail(open.get(), user.userId(), null).withReused(true);
            }
        }
        if (c.continuesAsNewAt(writer.now())) {
            List<ContextResolver.Resolved> about = new ArrayList<>();
            List<ConversationContext> earlier = new ArrayList<>(conversations.contextsOf(c.id()));
            earlier.sort((a, b) -> Boolean.compare(b.primary(), a.primary()));
            for (ConversationContext context : earlier) {
                contexts.find(context.ref()).filter(found -> found.customerId() == null
                        || found.customerId().equals(caller.customerId())).ifPresent(about::add);
            }
            Conversation next = writer.open(caller.customerId(), c.subject(), caller.actor(), about, null, c.id(),
                    true, c.projectId());
            return views.detail(next, user.userId(), null);
        }
        if (c.reopensAt(writer.now())) {
            UUID agent = c.assignedAgentId();
            c.reopen(caller.actor(), writer.now(), writer.resolutionDue(writer.now()));
            writer.save(c, agent);
            cards.closeSurveysUnlessResolved(c);   // audit B1
            if (writer.rerouteReopened(c)) {
                writer.changed(c, agent);
            }
            notices.reopened(c);
        }
        return views.detail(c, user.userId(), null);
    }

    /**
     * The customer rates a resolved conversation (CSAT, 16 §4.6 step 18): 1 to 5 stars and an optional comment, once.
     * The survey card, if one is open, shows the rating.
     *
     * @throws BusinessException {@code CHAT_CSAT_NOT_OPEN}; {@code CHAT_CSAT_ALREADY_GIVEN}
     */
    public ChatConversationView rate(CurrentUser user, UUID conversationId, Integer score, String comment) {
        ChatCallers.CustomerCaller caller = callers.customer(user);
        Conversation c = writer.lockOwn(conversationId, caller.customerId());
        int stars = score == null ? 0 : score;
        actions.rate(c, caller.actor(), stars, comment);
        for (ChatMessage survey : messages.openCardsIn(c.id(), CardKind.CSAT_SURVEY)) {
            cards.update(survey.id(), CardState.ACTED, ((com.fasterxml.jackson.databind.node.ObjectNode) cards
                    .readPayload(survey.card().payloadJson())).put("score", stars), caller.actor(),
                    CardActions.RATE, "{\"score\":" + stars + "}");
        }
        return views.detail(writer.lockOwn(conversationId, caller.customerId()), user.userId(), null);
    }

    /** The customer's badge: conversations with something unread, and the messages unread in them. */
    @Transactional(readOnly = true)
    public ChatMessageRepository.UnreadTotal unread(CurrentUser user) {
        ChatCallers.CustomerCaller caller = callers.customer(user);
        return messages.unreadTotal(user.userId(), Audience.CUSTOMER, caller.customerId(), null,
                ReadScope.all());
    }

    private ConversationWriter.Posted postText(Conversation c, ChatCallers.CustomerCaller caller, String text,
                                               String clientMessageId, ChatDeals.Thread thread) {
        return writer.post(c, caller.actor(), clientMessageId, text,
                conversation -> conversation.acceptCustomerMessage(caller.actor(), writer.now(),
                        writer.due(writer.now())),
                seq -> thread.place(ChatMessage.text(Identifiers.newId(), c.id(), seq, caller.actor(), text,
                        blankToNull(clientMessageId), null, writer.now())));
    }

    private Conversation own(CurrentUser user, UUID conversationId) {
        UUID customerId = callers.customer(user).customerId();
        return conversations.findById(conversationId).filter(c -> c.customerId().equals(customerId))
                .orElseThrow(() -> new BusinessException(ErrorCode.CHAT_CONVERSATION_NOT_FOUND));
    }

    static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /** A context named by its kind and id from a request; null when neither is given. */
    public static ContextRef ref(ContextKind kind, UUID id) {
        if (kind == null && id == null) {
            return null;
        }
        if (kind == null || id == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A context is a kind and an id").localized("refusal.chat.contextIncomplete");
        }
        return new ContextRef(kind, id);
    }
}
