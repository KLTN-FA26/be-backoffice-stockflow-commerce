package com.stockflow.chat.internal.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockflow.chat.api.PostedCard;
import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.Audience;
import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.CardState;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.ContextKind;
import com.stockflow.chat.internal.domain.ContextRef;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationEventType;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.chat.internal.domain.MessageKind;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.customer.api.CustomerService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Puts cards into conversations and keeps them in step with their documents (kltn-docs 16 §3 Output, BR-01, BR-03):
 * the one place a card is written, so every card is logged (CARD_SENT, CARD_ACTION, CARD_STATE_CHANGED) and pushed the
 * same way, whichever module's event or which side's action caused it.
 *
 * <p><b>Which conversation a card goes to</b> (owner decision Q8 of 2026-12-03, design §7.0, replacing the five tiers
 * of D88). A customer has one conversation per design project and one general conversation. The card of a document of
 * project X - a request, a quote, a supplement, a contract, a sample round, an installment, an invoice, an after-sales
 * case - goes to X's conversation, opened under {@code chat-open:<customer>} if none is open, so two first cards at once
 * open one; a document of no project (a quote made before quotes named projects) goes to the general conversation. The
 * project is the document's own, else that of a related document (an invoice's order). A conversation the customer
 * is typing in when they ask for a quote is the project's own conversation or the general one: from the general one the
 * request card lands in the project's conversation (design §7.5). The card's document is attached to the conversation
 * it lands in, so the card names it and the document's page lists the conversation. Every card's payload names its
 * project ({@code projectId}, {@code projectName}, 7.6), kept when a later update draws the payload again.</p>
 */
@Service
@Transactional
public class ChatCards {

    /**
     * A card to put into a customer's conversation.
     *
     * @param related   documents whose open conversation is the next best place, in order
     * @param sentBy    the staff account whose action produced it (a quote sent); null when the system did
     * @param asksSales whether the card asks Sales to do something (a quote request, 16 BR-11): a conversation opened for
     *                  it starts the first-response clock; one opened for an invoice or a parcel does not
     */
    public record NewCard(UUID customerId, ContextRef about, List<ContextRef> related, CardKind kind,
                          JsonNode payload, String fallbackText, UUID sentBy, boolean asksSales) {

        public NewCard {
            Objects.requireNonNull(customerId, "customerId");
            Objects.requireNonNull(about, "about");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(payload, "payload");
            related = related == null ? List.of() : List.copyOf(related);
        }
    }

    private final ConversationRepository conversations;
    private final ChatMessageRepository messages;
    private final ConversationWriter writer;
    private final ContextResolver contexts;
    private final ChatViews views;
    private final ChatBroadcaster broadcaster;
    private final CustomerService customers;
    private final ChatDeals deals;
    private final ObjectMapper json;
    private final Clock clock;

    public ChatCards(ConversationRepository conversations, ChatMessageRepository messages, ConversationWriter writer,
                     ContextResolver contexts, ChatViews views, ChatBroadcaster broadcaster,
                     CustomerService customers, ChatDeals deals, ObjectMapper json, Clock clock) {
        this.deals = deals;
        this.conversations = conversations;
        this.messages = messages;
        this.writer = writer;
        this.contexts = contexts;
        this.views = views;
        this.broadcaster = broadcaster;
        this.customers = customers;
        this.json = json;
        this.clock = clock;
    }

    /**
     * Posts {@code card} into the customer's conversation as described on the class.
     *
     * @throws BusinessException {@code CHAT_CONTEXT_NOT_FOUND} when the document is not the customer's (BR-02)
     */
    public PostedCard post(NewCard card) {
        ContextResolver.Resolved about = contexts.requireOwnedBy(card.about(), card.customerId(), false);
        Actor sender = card.sentBy() == null ? Actor.system() : Actor.agent(card.sentBy(), false);
        UUID projectId = projectOf(card, about);
        Conversation c = writer.openOfProject(card.customerId(), projectId, null,
                sender.isStaff() ? sender : Actor.system(), List.of(about), null, null, card.asksSales())
                .conversation();
        UUID contextId = attach(c, about.ref(), sender);
        return postInto(c, contextId, card.kind(), withProject(card.payload(), projectId), card.fallbackText(),
                sender);
    }

    /** The card's project: its document's, else the first related document's that names one (an invoice's order). */
    private UUID projectOf(NewCard card, ContextResolver.Resolved about) {
        Optional<UUID> found = contexts.projectOf(about);
        for (ContextRef related : card.related()) {
            if (found.isPresent()) {
                break;
            }
            found = contexts.find(related).filter(r -> card.customerId().equals(r.customerId()))
                    .flatMap(contexts::projectOf);
        }
        return found.orElse(null);
    }

    /** The payload naming its project, for the card and the dossier (design §7.6); the general one names none. */
    private JsonNode withProject(JsonNode payload, UUID projectId) {
        if (projectId == null || !(payload instanceof ObjectNode object) || object.hasNonNull("projectId")) {
            return payload;
        }
        ObjectNode named = object.deepCopy();
        named.put("projectId", projectId.toString());
        named.put("projectName", contexts.find(new ContextRef(ContextKind.DESIGN_PROJECT, projectId))
                .map(ContextResolver.Resolved::label).orElse(null));
        return named;
    }

    /** A payload drawn again keeps the project the card was posted with, which its document's module does not name. */
    private JsonNode keepProject(JsonNode payload, String storedJson) {
        if (!(payload instanceof ObjectNode object) || object.has("projectId")) {
            return payload;
        }
        JsonNode stored = readPayload(storedJson);
        if (!stored.hasNonNull("projectId")) {
            return payload;
        }
        ObjectNode kept = object.deepCopy();
        kept.set("projectId", stored.get("projectId"));
        kept.set("projectName", stored.get("projectName"));
        return kept;
    }

    /**
     * Posts a card into {@code c}, which the caller locked: the conversation's own cards (a CSAT survey) and those Sales
     * send from inside it (transfer details). The card belongs to the deal of the document its payload names
     * ({@link ChatDeals#ofCard}, chat by deal), when there is one.
     *
     * @param contextId the conversation's context the card is about; null for none
     */
    public PostedCard postInto(Conversation c, UUID contextId, CardKind kind, JsonNode payload, String fallbackText,
                               Actor sender) {
        Instant now = clock.instant();
        String body = write(payload);
        com.stockflow.chat.internal.domain.DealTag deal = deals.ofCard(kind, payload, c.customerId());
        ConversationWriter.Posted posted = writer.post(c, sender, null, fallbackText,
                conversation -> conversation.acceptCard(sender, now),
                seq -> ChatMessage.card(Identifiers.newId(), c.id(), seq, sender, kind, body, contextId, fallbackText,
                        now).withCardDeal(deal));
        c.logMessageAction(ConversationEventType.CARD_SENT, sender, posted.message().id(), contextId, null,
                "{\"card\":\"" + kind.name() + "\"}", now);
        conversations.append(c.pullLog());
        return new PostedCard(c.id(), posted.message().id(), posted.message().seq());
    }

    /**
     * Audit B1: a rating is asked of a RESOLVED conversation only (16 §4.6 step 18; {@code Conversation.rate} refuses
     * otherwise), so its open survey card closes as soon as the conversation is anything else - reopened by the customer
     * or by Sales, written to again within its window, or closed for good - and never offers a RATE the server refuses.
     * A later resolution asks again with a new card. Call it after the conversation's change, in its transaction.
     *
     * @return how many survey cards were closed
     */
    public int closeSurveysUnlessResolved(Conversation c) {
        if (c.status() == com.stockflow.chat.internal.domain.ConversationStatus.RESOLVED) {
            return 0;
        }
        int closed = 0;
        for (ChatMessage survey : messages.openCardsIn(c.id(), CardKind.CSAT_SURVEY)) {
            // Inside a change of the conversation that is saved and told on its own: no second stamp, no second event.
            if (update(survey.id(), CardState.CLOSED, null, Actor.system(), null, null, false)) {
                closed++;
            }
        }
        return closed;
    }

    /**
     * A card's new state and payload, from an action on it ({@code actor} a person, {@code action} named: logged as
     * CARD_ACTION) or from its document moving (logged as CARD_STATE_CHANGED when the state changed; a payload that
     * only shows fresher figures is not a consequential action and is not logged). Nothing changes when both are what
     * the card has already - which is what a listener redelivered, or following an action taken on the card, finds.
     *
     * @param payload the new payload; null to keep it
     * @return whether the card changed
     */
    public boolean update(UUID messageId, CardState state, JsonNode payload, Actor actor, String action,
                          String detailJson) {
        return update(messageId, state, payload, actor, action, detailJson, true);
    }

    /**
     * {@link #update(UUID, CardState, JsonNode, Actor, String, String)}; {@code moves} says whether a consequential
     * change (an action on the card, a new state, a document's move with its detail) also moves the conversation: it
     * is stamped as changed and told, so the staff queue lists it first (a customer accepting a quote or signing a
     * contract must not leave the conversation buried). False inside a change that saves and tells it anyway.
     */
    private boolean update(UUID messageId, CardState state, JsonNode payload, Actor actor, String action,
                           String detailJson, boolean moves) {
        ChatMessage found = messages.findById(messageId, Audience.STAFF).filter(m -> m.kind() == MessageKind.CARD)
                .orElseThrow(() -> new BusinessException(ErrorCode.CHAT_MESSAGE_NOT_FOUND));
        Conversation c = writer.lock(found.conversationId());
        ChatMessage card = messages.findById(messageId, Audience.STAFF).orElseThrow();
        String next = payload == null ? null : write(keepProject(payload, card.card().payloadJson()));
        boolean samePayload = next == null || sameJson(card.card().payloadJson(), next);
        boolean sameState = state == null || state == card.card().state();
        boolean acted = action != null && actor.type() != com.stockflow.chat.internal.domain.SenderType.SYSTEM;
        if (samePayload && sameState && !acted) {
            return false;
        }
        Instant now = clock.instant();
        // Chat by deal: a card whose deal was not known when it was posted takes it once its payload names it - a quote
        // request answered with the quote drawn from it. Set once: a card that has one keeps it.
        com.stockflow.chat.internal.domain.DealTag deal = card.deal() != null || next == null ? null
                : deals.ofCard(card.card().kind(), readPayload(next), c.customerId());
        ChatMessage updated = messages.save(card.withCard(state, next, now).withCardDeal(deal));
        if (acted || !sameState) {
            String detail = detailJson != null ? detailJson
                    : "{\"state\":\"" + updated.card().state().name() + "\"}";
            c.logMessageAction(acted ? ConversationEventType.CARD_ACTION : ConversationEventType.CARD_STATE_CHANGED,
                    actor, card.id(), card.contextId(), action, detail, now);
            conversations.append(c.pullLog());
        }
        broadcaster.message(ChatEvent.MESSAGE_UPDATED, views.message(updated), writer.customerAccounts(c));
        if (moves && (acted || !sameState || detailJson != null)) {
            writer.touched(c);
        }
        return true;
    }

    /** Every card of {@code kind} about {@code ref} still OPEN, but {@code keep}, becomes SUPERSEDED: a newer one came. */
    public void supersede(ContextRef ref, CardKind kind, UUID keep) {
        for (ChatMessage card : messages.cardsAbout(ref, kind)) {
            if (card.card().state() == CardState.OPEN && !card.id().equals(keep)) {
                // A newer card came, and posting it moved the conversation already.
                update(card.id(), CardState.SUPERSEDED, null, Actor.system(), null, null, false);
            }
        }
    }

    /** Who acted, as the chat names them: the customer's portal account, a staff member, or the system for null. */
    public Actor actorOf(UUID userId) {
        if (userId == null) {
            return Actor.system();
        }
        return customers.findByUserId(userId).isPresent() ? Actor.customer(userId) : Actor.agent(userId, false);
    }

    /** {@code payload} as a JSON object; the card refuses anything else ({@code ck_message_card}). */
    public JsonNode readPayload(String payloadJson) {
        try {
            JsonNode node = json.readTree(payloadJson);
            if (node == null || !node.isObject()) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A card's payload is a JSON object");
            }
            return node;
        } catch (JsonProcessingException malformed) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A card's payload is a JSON object");
        }
    }

    /**
     * Attaches {@code ref} to {@code c} unless it is there already, as the system or the staff member who sent the
     * card. The first context of a conversation is its primary one.
     *
     * @return the context's id
     */
    public UUID attach(Conversation c, ContextRef ref, Actor by) {
        return writer.attach(c, ref, by);
    }

    private String write(JsonNode payload) {
        if (payload == null || !payload.isObject()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A card's payload is a JSON object");
        }
        try {
            return json.writeValueAsString(payload);
        } catch (JsonProcessingException unwritable) {
            throw new IllegalStateException("A card's payload could not be written", unwritable);
        }
    }

    private boolean sameJson(String a, String b) {
        try {
            return json.readTree(a).equals(json.readTree(b));
        } catch (JsonProcessingException malformed) {
            return false;
        }
    }
}
