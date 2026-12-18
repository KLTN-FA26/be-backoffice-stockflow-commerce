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
import com.stockflow.contracts.PricingRequestCreated;
import com.stockflow.design.api.QuoteRequests;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * What a quote request's card shows once Sales confirmed a pricing request from it (quote rework 18/12, HOP-DONG-API
 * §6.9): the card ACTED with the request's number on it, so it offers {@code CONFIRM_REQUEST} no more. Sales confirm in
 * the back office, never on the card, so this follows {@link PricingRequestCreated} after commit; the quote drawn later
 * from the costed request reaches the same card through {@link QuoteRequestAnswers}.
 *
 * <p>Only a request confirmed from a customer's design request (source {@code QUOTE_REQUEST}) names a card. A redelivered
 * event, or a revision of the same request, finds the card carrying a pricing request already and changes nothing: the
 * card names the first confirmed. The conversation is locked before the card is read, as every writer of the card does,
 * so the request's closing refresh ({@code DocumentCards}) keeps what this wrote.</p>
 */
@Service
@Transactional
public class PricingRequestCardAnswers {

    private final ChatCards cards;
    private final ChatMessageRepository messages;
    private final ConversationWriter writer;
    private final QuoteRequests quoteRequests;

    public PricingRequestCardAnswers(ChatCards cards, ChatMessageRepository messages, ConversationWriter writer,
                                     QuoteRequests quoteRequests) {
        this.cards = cards;
        this.messages = messages;
        this.writer = writer;
        this.quoteRequests = quoteRequests;
    }

    /** The cards of the design request the pricing request was confirmed from, in any conversation. */
    @Transactional(readOnly = true)
    public List<QuoteRequestAnswers.RequestCard> cardsOf(PricingRequestCreated event) {
        if (!"QUOTE_REQUEST".equals(event.source()) || event.sourceQuoteRequestId() == null) {
            return List.of();
        }
        UUID requestId = event.sourceQuoteRequestId();
        return quoteRequests.projectRequest(requestId)
                .map(r -> messages.cardsAbout(new ContextRef(ContextKind.DESIGN_PROJECT, r.projectId()),
                                CardKind.QUOTE_REQUEST).stream()
                        .filter(card -> requestId.toString()
                                .equals(cards.readPayload(card.card().payloadJson()).path("requestId").asText()))
                        .map(card -> new QuoteRequestAnswers.RequestCard(card.id(), card.conversationId())).toList())
                .orElse(List.of());
    }

    /** The card {@code located} answered by the pricing request, unless superseded or answered already. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void answerCard(PricingRequestCreated event, QuoteRequestAnswers.RequestCard located) {
        writer.lock(located.conversationId());
        ChatMessage card = messages.findById(located.cardId(), Audience.STAFF).orElseThrow();
        JsonNode payload = cards.readPayload(card.card().payloadJson());
        if (card.card().state() == CardState.SUPERSEDED || payload.hasNonNull("pricingRequestId")) {
            return;
        }
        cards.update(card.id(), CardState.ACTED, confirmed(payload, event), Actor.system(),
                CardActions.REQUEST_CONFIRMED, "{\"pricingRequestId\":\"" + event.pricingRequestId() + "\"}");
    }

    /**
     * The card's payload once confirmed: the request as it was, its status CLOSED - confirming closed it (D2) - the
     * pricing request on it, and its outcome QUOTED (answered), as the design module reads a request answered by one.
     */
    static ObjectNode confirmed(JsonNode old, PricingRequestCreated event) {
        ObjectNode next = (ObjectNode) old.deepCopy();
        next.put("status", "CLOSED");
        next.put("pricingRequestId", event.pricingRequestId().toString());
        next.put("pricingRequestNumber", event.requestNumber());
        String outcome = next.path("outcome").asText(null);
        if (outcome == null || "CLOSED".equals(outcome)) {
            next.put("outcome", "QUOTED");
        }
        return next;
    }
}
