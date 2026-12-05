package com.stockflow.chat.internal.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.Audience;
import com.stockflow.chat.internal.domain.BusinessHours;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationContext;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.chat.internal.domain.ConversationStatus;
import com.stockflow.chat.internal.domain.InternalRequest;
import com.stockflow.chat.internal.domain.InternalRequestRepository;
import com.stockflow.chat.internal.domain.LogEntry;
import com.stockflow.chat.internal.domain.ReadMarkers;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.design.api.CustomerDesign;
import com.stockflow.design.api.CustomerDesigns;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Builds the chat's views from the aggregates, a list at a time: one query per kind of fact (names, last messages,
 * unread counts, contexts) for a whole page, never one per row.
 *
 * <p>What the customer may see is decided by the {@link Audience} handed in, which the message repository applies in
 * its queries; the staff-only fields of a conversation (the escalation reason, the moves open to the caller, whom it
 * waits for by name, the customer's code, the snooze, the open internal questions - CHAT-HOP-DONG §3.4) are only filled
 * for the staff.</p>
 */
@Component
public class ChatViews {

    private final ConversationRepository conversations;
    private final ChatMessageRepository messages;
    private final ReadMarkers markers;
    private final ContextResolver contexts;
    private final AgentDirectory agents;
    private final ChatPresence presence;
    private final CustomerService customers;
    private final ObjectMapper json;
    private final ChatProperties properties;
    private final InternalRequestRepository requests;
    private final CustomerDesigns designs;
    private final ChatDeals deals;
    private final Clock clock;

    public ChatViews(ConversationRepository conversations, ChatMessageRepository messages, ReadMarkers markers,
                     ContextResolver contexts, AgentDirectory agents, ChatPresence presence,
                     CustomerService customers, ObjectMapper json, ChatProperties properties,
                     InternalRequestRepository requests, CustomerDesigns designs, ChatDeals deals, Clock clock) {
        this.designs = designs;
        this.deals = deals;
        this.requests = requests;
        this.properties = properties;
        this.conversations = conversations;
        this.messages = messages;
        this.markers = markers;
        this.contexts = contexts;
        this.agents = agents;
        this.presence = presence;
        this.customers = customers;
        this.json = json;
        this.clock = clock;
    }

    /**
     * Messages as {@code audience} sees them; the caller read them through the same audience. What they quote and the
     * deals they belong to are read for the whole page at once (chat by deal).
     */
    public List<ChatMessageView> messages(List<ChatMessage> page, Audience audience) {
        return render(page, audience, Map.of());
    }

    /**
     * One message as whoever it is pushed to sees it: one the customer sees goes to the conversation's topic, which
     * both sides follow, so its deal is shown as the customer may see it; a staff-only one as the staff see it.
     */
    public ChatMessageView message(ChatMessage m) {
        return message(m, m.visibility() == com.stockflow.chat.internal.domain.Visibility.STAFF ? Audience.STAFF
                : Audience.CUSTOMER);
    }

    /** One message as {@code audience} sees it: the answer of a write to the writer. */
    public ChatMessageView message(ChatMessage m, Audience audience) {
        return render(List.of(m), audience, Map.of()).get(0);
    }

    /**
     * The views of {@code page}, in its order: the senders' names (beyond {@code known}), the messages quoted - those
     * {@code audience} sees - and the deals, each one read for the whole page.
     */
    private List<ChatMessageView> render(List<ChatMessage> page, Audience audience, Map<UUID, String> known) {
        if (page.isEmpty()) {
            return List.of();
        }
        Set<UUID> quotedIds = page.stream().map(ChatMessage::replyToId).filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, ChatMessage> quoted = quotedIds.isEmpty() ? Map.of() : messages.findAll(quotedIds, audience);
        Set<UUID> people = new HashSet<>();
        page.forEach(m -> people.add(m.senderId()));
        quoted.values().forEach(m -> people.add(m.senderId()));
        people.remove(null);
        people.removeAll(known.keySet());
        Map<UUID, String> names = new java.util.HashMap<>(known);
        if (!people.isEmpty()) {
            names.putAll(agents.names(people));
        }
        List<com.stockflow.chat.internal.domain.DealTag> tags = page.stream().map(ChatMessage::deal)
                .filter(java.util.Objects::nonNull).toList();
        Map<com.stockflow.chat.internal.domain.DealTag, ChatMessageView.Deal> dealViews = tags.isEmpty() ? Map.of()
                : deals.views(tags, audience == Audience.CUSTOMER);
        // Map.of() refuses a null key: a message quoting nothing, or of no deal, is not looked up.
        return page.stream().map(m -> message(m, names,
                replyTo(m.replyToId() == null ? null : quoted.get(m.replyToId()), names),
                m.deal() == null ? null : dealViews.get(m.deal()))).toList();
    }

    /** The quote above a reply: the message quoted, as its reader may see it; null when there is none to show. */
    private ChatMessageView.ReplyTo replyTo(ChatMessage quoted, Map<UUID, String> names) {
        if (quoted == null) {
            return null;
        }
        boolean deleted = quoted.deletedAt() != null;
        String excerpt = deleted || quoted.kind() == com.stockflow.chat.internal.domain.MessageKind.CARD
                || quoted.body() == null ? null : excerpt(quoted.body());
        ChatMessage.Card card = quoted.card();
        return new ChatMessageView.ReplyTo(quoted.id(), quoted.seq(), quoted.kind(), quoted.senderType(),
                name(names, quoted.senderId()), excerpt, card == null ? null : card.kind(),
                card == null || deleted ? null : numberOf(parse(card.payloadJson())), deleted);
    }

    private static String excerpt(String body) {
        return body.length() <= ChatMessageView.ReplyTo.EXCERPT ? body
                : body.substring(0, ChatMessageView.ReplyTo.EXCERPT - 1) + "…";
    }

    /**
     * List rows of conversations, for {@code viewerId} (whose unread counts they show).
     *
     * @param staff the staff member looking, or null for the customer
     */
    public List<ChatConversationView> rows(List<Conversation> page, UUID viewerId, Actor staff) {
        return rows(page, viewerId, staff, true);
    }

    /**
     * The row pushed to the user queues of the people who read the conversation as theirs (the agent, the working owner,
     * the cover in force: {@link ChatAccess#rowRecipients}): one payload for all of them, so it is no one's view. Its
     * {@code nextStatuses} are the agent in charge's (what they always were for an assigned conversation), and the
     * reader's own {@code canReply}, {@code canClaim}, {@code canAssign} are left null - a client reads them from its
     * own GET. Never published on the staff queue topic, which every staff member follows (role screens §C-C).
     */
    public ChatConversationView staffBroadcastRow(Conversation c) {
        UUID inCharge = c.assignedAgentId() == null ? new UUID(0L, 0L) : c.assignedAgentId();
        return rows(List.of(c), null, Actor.agent(inCharge, false), false).get(0);
    }

    private List<ChatConversationView> rows(List<Conversation> page, UUID viewerId, Actor staff, boolean forViewer) {
        if (page.isEmpty()) {
            return List.of();
        }
        Audience audience = staff == null ? Audience.CUSTOMER : Audience.STAFF;
        List<UUID> ids = page.stream().map(Conversation::id).toList();
        Map<UUID, ChatMessage> last = messages.lastOf(ids, audience);
        Map<UUID, Long> unread = viewerId == null ? Map.of() : messages.unread(ids, viewerId, audience);
        Map<UUID, List<ConversationContext>> about = conversations.contextsOf(ids);
        Map<UUID, CustomerLabel> labels = customers.labels(page.stream().map(Conversation::customerId)
                .collect(Collectors.toSet()));
        Map<UUID, InternalRequest> oldest = staff == null ? Map.of() : requests.oldestOpenOf(ids);
        Map<UUID, Long> openRequests = staff == null ? Map.of() : requests.openCounts(ids);
        Map<UUID, ChatMessage> waitingCards = messages.latestOpenCardOf(ids);
        Set<UUID> projectIds = page.stream().map(Conversation::projectId).filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, CustomerDesign> projects = projectIds.isEmpty() ? Map.of() : designs.projects(projectIds);
        Set<UUID> people = new HashSet<>();
        page.forEach(c -> {
            people.add(c.assignedAgentId());
            people.add(c.escalatedToId());
        });
        oldest.values().forEach(r -> people.add(r.assigneeId()));
        last.values().forEach(m -> people.add(m.senderId()));
        Map<UUID, String> names = agents.names(people);
        Map<UUID, ChatMessageView> lastViews = render(new ArrayList<>(last.values()), audience, names).stream()
                .collect(Collectors.toMap(ChatMessageView::conversationId, v -> v));
        Instant now = clock.instant();
        return page.stream().map(c -> {
            ChatMessage newest = last.get(c.id());
            List<ChatConversationView.Context> rows = about.getOrDefault(c.id(), List.of()).stream()
                    .map(x -> new ChatConversationView.Context(x.id(), x.ref().kind(), x.ref().id(), x.primary(), null,
                            null, null, null, null, x.attachedAt())).toList();
            CustomerLabel label = labels.get(c.customerId());
            ChatConversationView row = view(c, staff, forViewer, label == null ? null : label.name(),
                    name(names, c.assignedAgentId()), now, newest == null ? null : lastViews.get(c.id()),
                    unread.getOrDefault(c.id(), 0L), rows, null);
            return row.withHandling(handling(c, staff, forViewer, label, oldest.get(c.id()),
                    openRequests.getOrDefault(c.id(), 0L), names, now, project(c, projects),
                    latestStatus(waitingCards.get(c.id()))));
        }).toList();
    }

    /**
     * The overhaul's fields of one conversation (CHAT-HOP-DONG §3.4): whom it waits on - the pure
     * {@link Conversation#waitingOn} given its oldest open internal question - and, for the staff, by name; and what the
     * staff caller may do, asked of the aggregate's own predicates as the older {@code can*} are.
     */
    private ChatConversationView.Handling handling(Conversation c, Actor staff, boolean forViewer, CustomerLabel label,
                                                   InternalRequest oldest, long openRequests, Map<UUID, String> names,
                                                   Instant now, ChatConversationView.Project project,
                                                   ChatConversationView.LatestStatus latestStatus) {
        Conversation.Waiting waiting = c.waitingOn(oldest == null ? null : oldest.askedAt(),
                oldest == null ? null : oldest.assigneeId());
        boolean isStaff = staff != null;
        boolean viewer = isStaff && forViewer;
        boolean open = !c.status().isEnded();
        return new ChatConversationView.Handling(c.general(), waiting.on(), waiting.since(),
                isStaff && waiting.who() != null ? new ChatConversationView.Person(waiting.who(),
                        name(names, waiting.who())) : null,
                isStaff ? c.awaitingReplySince() : null, isStaff && label != null ? label.code() : null,
                isStaff ? c.escalatedToId() : null, isStaff ? name(names, c.escalatedToId()) : null,
                isStaff ? c.escalatedAt() : null, isStaff ? c.snoozedUntil() : null,
                viewer ? staff.userId().equals(c.snoozedBy()) : null, isStaff ? (int) openRequests : null,
                c.mergedIntoId(), null, null,
                viewer ? c.snoozableBy(staff) : null,
                // canMerge: never. A merge stays inside one project (audit round 2 C1), and a customer has at most one
                // open conversation per project and one general (uk_conversation_open_project / _general), so no
                // open conversation has a candidate; offering the action would only lead to a refusal.
                viewer ? Boolean.FALSE : null,
                viewer ? c.status().isEnded() && c.mergedIntoId() == null && c.steers(staff) : null,
                viewer ? c.takeOverOpenTo(staff) : null,
                viewer ? open && c.steers(staff) : null, project, latestStatus);
    }

    private static ChatConversationView.Project project(Conversation c, Map<UUID, CustomerDesign> projects) {
        if (c.projectId() == null) {
            return null;
        }
        CustomerDesign found = projects.get(c.projectId());
        return new ChatConversationView.Project(c.projectId(), found == null ? null : found.name());
    }

    /** The number fields the cards carry, a card's own document's first. */
    private static final List<String> NUMBER_FIELDS = List.of("number", "quoteNumber", "contractNumber",
            "rmaNumber", "productionOrderCode", "orderNumber", "code");

    /** The number a card's payload names its document by, its own document's first; null for none. */
    private static String numberOf(JsonNode payload) {
        if (payload != null) {
            for (String field : NUMBER_FIELDS) {
                if (payload.hasNonNull(field) && !payload.get(field).asText().isBlank()) {
                    return payload.get(field).asText();
                }
            }
        }
        return null;
    }

    private ChatConversationView.LatestStatus latestStatus(ChatMessage card) {
        if (card == null || card.card() == null) {
            return null;
        }
        JsonNode payload = parse(card.card().payloadJson());
        String number = numberOf(payload);
        String status = payload != null && payload.hasNonNull("status") ? payload.get("status").asText() : null;
        return new ChatConversationView.LatestStatus(card.card().kind().name(), status, number, card.id(), card.seq(),
                card.sentAt());
    }

    /** A conversation's page: its contexts with their numbers and statuses, and everyone's read markers. */
    public ChatConversationView detail(Conversation c, UUID viewerId, Actor staff) {
        ChatConversationView row = rows(List.of(c), viewerId, staff).get(0);
        List<ChatConversationView.Context> about = new ArrayList<>();
        for (ConversationContext x : conversations.contextsOf(c.id())) {
            Optional<ContextResolver.Resolved> found = contexts.find(x.ref(), staff == null);
            about.add(new ChatConversationView.Context(x.id(), x.ref().kind(), x.ref().id(), x.primary(),
                    found.map(ContextResolver.Resolved::label).orElse(null),
                    found.map(ContextResolver.Resolved::status).orElse(null),
                    found.map(ContextResolver.Resolved::productId).orElse(null),
                    found.map(ContextResolver.Resolved::sku).orElse(null),
                    found.map(ContextResolver.Resolved::slug).orElse(null), x.attachedAt()));
        }
        List<ChatReadMarkerView> read = markers.of(c.id()).stream()
                .map(m -> new ChatReadMarkerView(c.id(), m.userId(), m.readerType(), m.seq(), m.at())).toList();
        List<ChatConversationView.MergedFrom> merged = conversations.mergedInto(c.id()).stream()
                .map(source -> new ChatConversationView.MergedFrom(source.id(), source.subject(), source.createdAt(),
                        source.mergedAt(), source.lastMessageSeq())).toList();
        return new ChatConversationView(row.id(), row.customerId(), row.customerName(), row.subject(), row.status(),
                row.nextStatuses(), row.assignedAgentId(), row.assignedAgentName(), row.agentOnline(),
                row.escalationReason(), row.firstResponseDueAt(), row.firstRespondedAt(), row.firstResponseOverdue(),
                row.resolutionDueAt(), row.resolutionOverdue(), row.reopenUntil(), row.continuedFromId(),
                row.createdAt(), row.lastMessageAt(), row.lastSeq(), row.unread(), row.lastMessage(), about, read,
                row.withinBusinessHours(), row.expectedResponseAt(), row.resolvedAt(), row.canRate(), row.csatScore(), row.csatComment(), row.csatSubmittedAt(),
                row.canReply(), row.canClaim(), row.canAssign(), row.priority(), row.modifiedOrCreatedAt(),
                row.handling().withMergedFrom(merged));
    }

    public List<ChatLogEntryView> log(List<LogEntry> entries) {
        Set<UUID> people = new HashSet<>();
        entries.forEach(e -> {
            people.add(e.actorId());
            people.add(e.targetUserId());
        });
        Map<UUID, String> names = agents.names(people);
        return entries.stream().map(e -> new ChatLogEntryView(e.id(), e.type(), e.actorType(), e.actorId(),
                name(names, e.actorId()), e.at(), e.from(), e.to(), e.contextId(), e.messageId(), e.targetUserId(),
                name(names, e.targetUserId()), e.note(), parse(e.detailJson()))).toList();
    }

    /**
     * One conversation as {@code staff} sees it (or the customer, when null). What the staff caller is offered - the
     * moves, replying, taking it, handing it on - is asked of the aggregate's own predicates, the ones its methods
     * enforce, so a button the view shows is never answered with {@code CHAT_NOT_ASSIGNEE}.
     *
     * @param forViewer whether {@code staff} is the person looking; false for the queue's realtime row
     */
    private ChatConversationView view(Conversation c, Actor staff, boolean forViewer, String customerName,
                                      String agentName, Instant now, ChatMessageView newest, long unread,
                                      List<ChatConversationView.Context> about, List<ChatReadMarkerView> read) {
        Conversation.Snapshot s = c.snapshot();
        BusinessHours hours = properties.businessHours();
        Set<ConversationStatus> next = staff == null ? null : c.movesOpenTo(staff);
        boolean viewer = staff != null && forViewer;
        long lastSeq = staff != null ? s.lastMessageSeq() : newest == null ? 0 : newest.seq();
        Instant lastAt = staff != null ? s.lastMessageAt() : newest == null ? null : newest.sentAt();
        return new ChatConversationView(s.id(), s.customerId(), customerName, s.subject(), s.status(), next,
                s.assignedAgentId(), agentName, presence.isOnline(s.assignedAgentId()),
                staff == null ? null : s.escalationReason(), s.firstResponseDueAt(), s.firstRespondedAt(),
                c.firstResponseOverdueAt(now), staff == null ? null : s.resolutionDueAt(),
                staff != null && c.resolutionOverdueAt(now), s.reopenUntil(), s.continuedFromId(), s.createdAt(),
                lastAt, lastSeq, unread, newest, about, read, hours.isOpenAt(now), expectedResponseAt(c, hours, now),
                s.resolvedAt(), s.status() == ConversationStatus.RESOLVED && s.csatSubmittedAt() == null, s.csatScore(),
                staff == null ? null : s.csatComment(), s.csatSubmittedAt(),
                viewer ? c.answerableBy(staff) : null, viewer ? c.claimableBy(staff) : null,
                viewer ? c.assignableBy(staff) : null, staff != null && s.requeuedAt() != null,
                staff == null ? null : c.modifiedOrCreatedAt(), null);
    }

    private ChatMessageView message(ChatMessage m, Map<UUID, String> names, ChatMessageView.ReplyTo replyTo,
                                    ChatMessageView.Deal deal) {
        boolean deleted = m.deletedAt() != null;
        ChatMessage.Card card = m.card();
        return new ChatMessageView(m.id(), m.conversationId(), m.seq(), m.kind(), m.visibility(), m.senderType(),
                m.senderId(), name(names, m.senderId()), deleted ? null : m.body(), m.clientMessageId(), m.contextId(),
                card == null ? null : card(card, deleted),
                deleted ? List.of() : m.attachments().stream().map(a -> new ChatMessageView.Attachment(a.id(),
                        a.originalName(), a.contentType(), a.sizeBytes(), a.width(), a.height())).toList(),
                m.mentions(), m.sentAt(), m.editedAt(), deleted, replyTo, deal);
    }

    /**
     * When the customer can expect Sales (16 §4.1 step 3: shown outside business hours): the first answer's due time
     * while none came; otherwise, while the conversation goes on and Sales are not at work, their next opening.
     */
    static Instant expectedResponseAt(Conversation c, BusinessHours hours, Instant now) {
        if (c.status().isEnded()) {
            return null;
        }
        if (c.firstRespondedAt() == null && c.firstResponseDueAt() != null) {
            return c.firstResponseDueAt();
        }
        return hours.isOpenAt(now) ? null : hours.nextOpening(now);
    }

    private ChatMessageView.Card card(ChatMessage.Card card, boolean deleted) {
        JsonNode payload = deleted ? null : parse(card.payloadJson());
        CardActions.Available actions = CardActions.of(card.kind(), card.state(), payload);
        return new ChatMessageView.Card(card.kind(), card.state(), payload, card.updatedAt(), actions.customer(),
                actions.staff());
    }

    private JsonNode parse(String text) {
        if (text == null) {
            return null;
        }
        try {
            return json.readTree(text);
        } catch (JsonProcessingException malformed) {
            return null;
        }
    }

    /** A name from a lookup that may be an immutable map, which refuses a null key. */
    private static String name(Map<UUID, String> names, UUID id) {
        return id == null ? null : names.get(id);
    }
}
