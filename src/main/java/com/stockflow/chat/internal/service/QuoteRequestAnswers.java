package com.stockflow.chat.internal.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.Audience;
import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.CardState;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.ContextKind;
import com.stockflow.chat.internal.domain.ContextRef;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.contracts.QuoteDrawnFromRequest;
import com.stockflow.design.api.QuoteRequests;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What a quote request's card shows once Sales answered the request with a quote (kltn-docs 16 §4.2, BR-11), wherever
 * they pressed the button: the card ACTED with the quote on it, and the quote attached to the card's conversation, so
 * the quote's own card lands there when it is sent. The card's CREATE_QUOTE ({@link ChatCardActions}) does it in its
 * transaction; a quote drawn up from the back office's request inbox reaches the card through
 * {@link QuoteDrawnFromRequest}, after commit - both through {@link #answer}, so the card reads the same either way.
 *
 * <p>Redelivered events and the event of a quote drawn on the card itself find the card already carrying its quote
 * and change nothing. The request's own closing event ({@code DocumentCards}) is delivered alongside, and both read the
 * card under its conversation's lock, so whichever comes second sees what the first wrote: the refresh after the answer
 * keeps the quote on the card and leaves an ACTED card ACTED; the answer after the refresh puts the quote on the card
 * the refresh closed (see {@link #answerCard}).</p>
 */
@Service
@Transactional
public class QuoteRequestAnswers {

    private final ChatCards cards;
    private final ChatMessageRepository messages;
    private final ConversationWriter writer;
    private final QuoteRequests quoteRequests;

    public QuoteRequestAnswers(ChatCards cards, ChatMessageRepository messages, ConversationWriter writer,
                               QuoteRequests quoteRequests) {
        this.cards = cards;
        this.messages = messages;
        this.writer = writer;
        this.quoteRequests = quoteRequests;
    }

    /**
     * The card {@code card} of {@code c} (locked by the caller) answered by the quote: the quote attached to the
     * conversation, the card ACTED, logged as {@code by}'s CREATE_QUOTE.
     */
    public void answer(Conversation c, ChatMessage card, UUID quoteId, String quoteNumber, Actor by) {
        JsonNode old = cards.readPayload(card.card().payloadJson());
        cards.attach(c, new ContextRef(ContextKind.QUOTE, quoteId), by);
        cards.update(card.id(), CardState.ACTED, answered(old, quoteId, quoteNumber), by, CardActions.CREATE_QUOTE,
                "{\"quoteId\":\"" + quoteId + "\"}");
    }

    /** A quote request's card and the conversation it is in. */
    public record RequestCard(UUID cardId, UUID conversationId) {
    }

    /**
     * The cards of the request a quote was drawn up from, in any conversation; each is answered on its own. Only a
     * project's request is quoted (a quote is no longer asked on a single design), so the event's scope is always
     * {@code PROJECT}; any other names no card.
     */
    @Transactional(readOnly = true)
    public List<RequestCard> cardsOf(QuoteDrawnFromRequest event) {
        if (!"PROJECT".equals(event.scope())) {
            return List.of();
        }
        Optional<ContextRef> about = quoteRequests.projectRequest(event.requestId())
                .map(r -> new ContextRef(ContextKind.DESIGN_PROJECT, r.projectId()));
        return about.map(ref -> messages.cardsAbout(ref, CardKind.QUOTE_REQUEST).stream()
                .filter(card -> event.requestId().toString()
                        .equals(cards.readPayload(card.card().payloadJson()).path("requestId").asText()))
                .map(card -> new RequestCard(card.id(), card.conversationId())).toList()).orElse(List.of());
    }

    /**
     * A quote was drawn up from a request, perhaps outside the chat: its card {@code cardId}, unless it shows a quote
     * already or was superseded, is answered. The quote is attached only to a conversation still open - an ended one
     * is not reopened for it; its card still shows the answer.
     *
     * <p>In a transaction of its own, the conversation locked before the card is read: the request's closing event is
     * delivered at the same time and refreshes the same card, and a card read before that commit would be written back
     * stale (and refused on its version). Read under the lock, this answer always sees, and keeps, what the other
     * wrote - and the refresh reads the card the same way ({@code DocumentCards.refreshProjectCard}), so it keeps this
     * answer.</p>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void answerCard(QuoteDrawnFromRequest event, RequestCard located) {
        Conversation c = writer.lock(located.conversationId());
        ChatMessage card = messages.findById(located.cardId(), Audience.STAFF).orElseThrow();
        JsonNode payload = cards.readPayload(card.card().payloadJson());
        if (card.card().state() == CardState.SUPERSEDED || payload.hasNonNull("quoteId")) {
            return;
        }
        Actor by = cards.actorOf(event.drawnBy());
        if (c.status().isEnded()) {
            cards.update(card.id(), CardState.ACTED, answered(payload, event.quoteId(), event.quoteNumber()), by,
                    CardActions.CREATE_QUOTE, "{\"quoteId\":\"" + event.quoteId() + "\"}");
        } else {
            answer(c, card, event.quoteId(), event.quoteNumber(), by);
        }
    }

    /**
     * The card's payload once answered: the project's request as it was, its status CLOSED - drawing the quote closed
     * it - then the quote on it, and its outcome QUOTED. The request's closing event is delivered at the same time and
     * may refresh the card first, leaving outcome CLOSED (or none yet): that is the same close, so it reads QUOTED here
     * as {@code DocumentCards.keepQuote} reads it when the refresh comes second (audit round 2 C3). An outcome of its
     * own (MERGED, CLOSED_BY_STAFF) is kept.
     */
    static ObjectNode answered(JsonNode old, UUID quoteId, String quoteNumber) {
        ObjectNode next = (ObjectNode) old.deepCopy();
        next.put("status", "CLOSED");
        next.put("quoteId", quoteId.toString());
        next.put("quoteNumber", quoteNumber);
        String outcome = next.path("outcome").asText(null);
        if (outcome == null || "CLOSED".equals(outcome)) {
            next.put("outcome", "QUOTED");
        }
        return next;
    }
}
