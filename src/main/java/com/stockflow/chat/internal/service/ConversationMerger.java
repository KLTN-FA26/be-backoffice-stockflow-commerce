package com.stockflow.chat.internal.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.CardState;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationContext;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.chat.internal.domain.InternalRequest;
import com.stockflow.chat.internal.domain.InternalRequestRepository;
import com.stockflow.chat.internal.domain.ReadMarkers;
import com.stockflow.chat.internal.domain.Visibility;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Merges a conversation into another of the same customer (CHAT-HOP-DONG D7; 16 edge case "khách mở nhiều hội thoại
 * cho cùng một việc"), in the caller's transaction: the steps of D7 in order. The rule of who may merge what is the
 * aggregate's ({@link Conversation#mergeRefusal}), stated again by {@code check_conversation_lifecycle}.
 *
 * <p><b>Messages are not moved</b>: a message never changes conversation ({@code check_message_immutable}). The target
 * lists its merged sources ({@code mergedFrom}), and whoever reads the target reads them ({@link ChatAccess}). What is
 * still live moves: the source's documents (contexts), its open cards (re-posted into the target, the source's copy
 * SUPERSEDED with {@code payload.movedTo} so a customer holding the old copy is led to the new one, and the cards'
 * listeners find the moved one) and its open internal questions. Irreversible ([OWNER] O6).</p>
 *
 * <p><b>Lock order</b>: both conversations {@code FOR UPDATE} in ascending id → the source's open internal questions
 * (by id) → card rows. The source is stored closed before its questions move: {@code tg_internal_request} lets a
 * question follow only into the conversation its own was merged into. A question to someone the target already asks
 * cannot follow (one open question per person per conversation): it is withdrawn ({@code MERGED}) and they are
 * told.</p>
 */
@Component
public class ConversationMerger {

    private final ConversationWriter writer;
    private final ConversationRepository conversations;
    private final ChatMessageRepository messages;
    private final ChatCards cards;
    private final InternalRequestRepository requests;
    private final ReadMarkers markers;
    private final ChatStaffNotices notices;
    private final InternalRequests internalRequests;
    private final Clock clock;

    public ConversationMerger(ConversationWriter writer, ConversationRepository conversations,
                              ChatMessageRepository messages, ChatCards cards, InternalRequestRepository requests,
                              ReadMarkers markers, ChatStaffNotices notices, InternalRequests internalRequests,
                              Clock clock) {
        this.internalRequests = internalRequests;
        this.writer = writer;
        this.conversations = conversations;
        this.messages = messages;
        this.cards = cards;
        this.requests = requests;
        this.markers = markers;
        this.notices = notices;
        this.clock = clock;
    }

    /** The two conversations locked, in ascending id (D7 step 1): the source first in the result. */
    public Conversation[] lockBoth(UUID sourceId, UUID targetId) {
        if (sourceId.equals(targetId)) {
            Conversation only = writer.lock(sourceId);
            return new Conversation[] {only, only};
        }
        boolean sourceFirst = sourceId.compareTo(targetId) < 0;
        Conversation first = writer.lock(sourceFirst ? sourceId : targetId);
        Conversation second = writer.lock(sourceFirst ? targetId : sourceId);
        return sourceFirst ? new Conversation[] {first, second} : new Conversation[] {second, first};
    }

    /**
     * Merges {@code source} into {@code target}, both locked by {@link #lockBoth} and readable by {@code by}.
     *
     * @return the target, as it is now
     * @throws BusinessException {@code CHAT_MERGE_NOT_ALLOWED}, localized by reason
     */
    public Conversation merge(Actor by, Conversation source, Conversation target) {
        String refused = source.mergeRefusal(by, target);
        if (refused != null) {
            throw new BusinessException(ErrorCode.CHAT_MERGE_NOT_ALLOWED, "Not merged: " + refused)
                    .localized("refusal.chat." + refused);
        }
        Instant now = clock.instant();
        List<InternalRequest> openRequests = requests.openOfForUpdate(source.id());
        UUID sourceAgent = source.assignedAgentId();
        UUID targetAgent = target.assignedAgentId();

        // Step 2: the customer reads where the conversation went.
        systemLine(source, "Cuộc trò chuyện này đã được gộp vào " + quoted(target.subject(), "một cuộc trò chuyện khác"),
                now);

        // Step 3: the source's documents, non-primary unless the target has none.
        Map<UUID, UUID> contextOf = new HashMap<>();
        for (ConversationContext context : conversations.contextsOf(source.id())) {
            contextOf.put(context.id(), cards.attach(target, context.ref(), by));
        }

        // Step 4: every open card again in the target; the source's copy says where it went.
        int moved = 0;
        for (CardKind kind : CardKind.values()) {
            for (ChatMessage card : messages.openCardsIn(source.id(), kind)) {
                UUID context = card.contextId() == null ? null : contextOf.get(card.contextId());
                JsonNode payload = cards.readPayload(card.card().payloadJson());
                UUID posted = cards.postInto(target, context, kind, payload, card.body(), Actor.system()).messageId();
                ObjectNode marked = ((ObjectNode) payload).deepCopy();
                marked.put("movedTo", posted.toString());
                marked.put("movedToConversation", target.id().toString());
                cards.update(card.id(), CardState.SUPERSEDED, marked, Actor.system(), null,
                        "{\"state\":\"SUPERSEDED\",\"movedTo\":\"" + posted + "\"}");
                moved++;
            }
        }

        // Steps 6-7, 11: the target takes the source's wait; both snoozes end; both log MERGED.
        Conversation.MergeFacts facts = source.mergeFacts();
        String detail = "\"by\":\"" + by.userId() + "\",\"cards\":" + moved + ",\"contexts\":" + contextOf.size()
                + ",\"requests\":" + openRequests.size();
        target.absorb(by, facts, "{\"from\":\"" + source.id() + "\"," + detail + "}", now);
        writer.save(target, targetAgent, by.userId());

        // Step 8: nobody's badge keeps counting the source.
        long last = source.lastMessageSeq();
        for (ReadMarkers.Marker marker : markers.of(source.id())) {
            if (marker.seq() < last) {
                markers.advance(source.id(), marker.userId(), marker.readerType(), last, now);
            }
        }

        // Step 9: the source closes, merged.
        source.mergeInto(by, target, "{\"into\":\"" + target.id() + "\"," + detail + "}", now);
        writer.save(source, sourceAgent, by.userId());

        // Step 5: its open internal questions follow (only now: the database lets them follow a merge done) - but
        // one person has one open question per conversation (uk_internal_request_open): a question to someone the
        // target already asks is withdrawn (MERGED), and they are told; the target's question stays.
        for (InternalRequest request : openRequests) {
            if (requests.hasOpen(target.id(), request.assigneeId())) {
                // Logged on the source as INTERNAL_REQUEST_WITHDRAWN, reason MERGED.
                internalRequests.withdrawForMerge(source, request, by);
                continue;
            }
            request.moveTo(target.id(), request.contextId() == null ? null : contextOf.get(request.contextId()));
            requests.save(request);
        }

        // Step 10: the target says what came in.
        systemLine(target, "Đã gộp cuộc trò chuyện " + quoted(source.subject(), "khác") + " vào đây", now);
        notices.merged(source, sourceAgent, target, by.userId());
        return target;
    }

    private void systemLine(Conversation c, String text, Instant now) {
        writer.post(c, Actor.system(), null, text, conversation -> conversation.acceptSystemMessage(now),
                seq -> ChatMessage.system(Identifiers.newId(), c.id(), seq, text, Visibility.CUSTOMER, null, now));
    }

    private static String quoted(String subject, String otherwise) {
        return subject == null || subject.isBlank() ? otherwise : "«" + subject + "»";
    }

    /**
     * The conversations {@code c} may be merged into by {@code by}: the customer's other open ones it accepts, which
     * are only those of the same project (or, for a general conversation, none but general ones - and there is one).
     */
    public List<Conversation> candidates(Actor by, Conversation c) {
        List<Conversation> found = new ArrayList<>();
        for (Conversation other : conversations.findAllById(conversations.openOf(c.customerId()))) {
            if (c.mergeRefusal(by, other) == null) {
                found.add(other);
            }
        }
        found.sort(java.util.Comparator.comparing(Conversation::createdAt).thenComparing(Conversation::id));
        return found;
    }
}
