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
import com.stockflow.chat.internal.domain.MessageKind;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.order.api.QuoteCards;
import com.stockflow.order.api.QuotesFromRequests;
import com.stockflow.order.api.SampleRoundCards;
import com.stockflow.payment.api.CustomerInstallments;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The actions taken on cards (kltn-docs 16 BR-03): each is the owning module's own operation, called through its
 * {@code api} with its own checks, on behalf of whoever pressed the card - the chat changes no document itself. The card
 * then shows the result, and the action is logged on the conversation with who took it (BR-01).
 *
 * <p><b>Who acts.</b> The customer accepts or sends back a quote and answers a print sample (BR-10: "agent không duyệt
 * thay khách") - Sales are refused those, whatever the customer wrote. Sales draw up a quote from a project's quote request,
 * only once every design on it is approved (BR-11), and send transfer details, only as the system's card (BR-06). Each action is
 * offered only while the card is OPEN ({@link CardActions}); a document that moved meanwhile refuses it in its module,
 * which rolls the whole action back.</p>
 *
 * <p>Lock order: the conversation, then the document (inside its module's operation). The card listeners take only the
 * conversation, after the document's transaction committed, so the two never wait on each other in reverse.</p>
 */
@Service
@Transactional
public class ChatCardActions {

    private static final Set<String> CUSTOMER_ACTIONS = Set.of(CardActions.ACCEPT, CardActions.REQUEST_CHANGES,
            CardActions.APPROVE, CardActions.REQUEST_REPRINT, CardActions.RATE);

    /**
     * What a card's action carries.
     *
     * @param version  ACCEPT, REQUEST_CHANGES: the quote's version the customer saw (the card's own when null)
     * @param cartons  ACCEPT: cartons per quote line id; a line not named is accepted as proposed
     * @param note     REQUEST_CHANGES (feedback) and REQUEST_REPRINT (required) - what to change
     * @param score    RATE: 1 to 5
     * @param comment  RATE: optional
     */
    public record Action(String action, Long version, Map<UUID, Integer> cartons, String note, Integer score,
                         String comment, UUID productionOrderLineId) {

        public Action(String action, Long version, Map<UUID, Integer> cartons, String note, Integer score,
                      String comment) {
            this(action, version, cartons, note, score, comment, null);
        }
    }

    private final ChatCallers callers;
    private final ConversationWriter writer;
    private final ChatMessageRepository messages;
    private final ChatCards cards;
    private final DocumentCards documents;
    private final ChatViews views;
    private final QuoteCards quotes;
    private final QuotesFromRequests fromRequests;
    private final QuoteRequestAnswers answers;
    private final SampleRoundCards samples;
    private final CustomerInstallments installments;
    private final ChatAccess access;
    private final Clock clock;

    public ChatCardActions(ChatCallers callers, ConversationWriter writer, ChatMessageRepository messages,
                           ChatCards cards, DocumentCards documents, ChatViews views, QuoteCards quotes,
                           QuotesFromRequests fromRequests, QuoteRequestAnswers answers, SampleRoundCards samples,
                           CustomerInstallments installments, ChatAccess access, Clock clock) {
        this.callers = callers;
        this.access = access;
        this.writer = writer;
        this.messages = messages;
        this.cards = cards;
        this.documents = documents;
        this.views = views;
        this.quotes = quotes;
        this.fromRequests = fromRequests;
        this.answers = answers;
        this.samples = samples;
        this.installments = installments;
        this.clock = clock;
    }

    /**
     * The customer acts on a card of their own conversation.
     *
     * @throws BusinessException {@code CHAT_CONVERSATION_NOT_FOUND} / {@code CHAT_MESSAGE_NOT_FOUND} for another
     *         customer's; {@code CHAT_CARD_ACTION_NOT_ALLOWED} for an action the card does not offer them now; the
     *         document's own refusals
     */
    public ChatMessageView customerAct(CurrentUser user, UUID conversationId, UUID messageId, Action request) {
        ChatCallers.CustomerCaller caller = callers.customer(user);
        Conversation c = writer.lockOwn(conversationId, caller.customerId());
        ChatMessage card = cardOf(c, messageId, Audience.CUSTOMER);
        String action = requireOffered(card, request, true);
        JsonNode payload = cards.readPayload(card.card().payloadJson());
        Actor actor = caller.actor();
        switch (action) {
            case CardActions.ACCEPT -> {
                long version = request.version() != null ? request.version() : payload.path("version").asLong();
                QuoteCards.Card quote = quotes.accept(user, uuid(payload, "quoteId"), version, request.cartons());
                cards.update(card.id(), CardState.ACTED, documents.quotePayload(quote), actor, action,
                        "{\"quoteId\":\"" + quote.id() + "\",\"quoteStatus\":\"" + quote.status() + "\"}");
            }
            case CardActions.REQUEST_CHANGES -> {
                long version = request.version() != null ? request.version() : payload.path("version").asLong();
                QuoteCards.Card quote = quotes.requestChanges(user, uuid(payload, "quoteId"), version,
                        required(request.note(), "Say what to change in the quote", "refusal.chat.changesNote"));
                cards.update(card.id(), CardState.ACTED, documents.quotePayload(quote), actor, action,
                        "{\"quoteId\":\"" + quote.id() + "\",\"quoteStatus\":\"" + quote.status() + "\"}");
            }
            case CardActions.APPROVE, CardActions.REQUEST_REPRINT -> {
                boolean approved = CardActions.APPROVE.equals(action);
                String note = approved ? null : required(request.note(), "Say why the sample is to be printed again",
                        "refusal.chat.reprintNote");
                // D134: one SKU of the round when the card names it, else every SKU still waiting.
                SampleRoundCards.Card round = samples.answer(caller.customerId(), user.userId(),
                        uuid(payload, "roundId"), request.productionOrderLineId(), approved, note);
                // Some SKU still waiting: the card stays open for it.
                CardState state = "WAITING".equals(round.status()) ? null : CardState.ACTED;
                cards.update(card.id(), state, documents.samplePayload(round), actor, action,
                        "{\"roundId\":\"" + round.roundId() + "\",\"result\":\"" + round.status() + "\""
                                + (request.productionOrderLineId() == null ? ""
                                : ",\"productionOrderLineId\":\"" + request.productionOrderLineId() + "\"") + "}");
            }
            case CardActions.RATE -> {
                int score = request.score() == null ? 0 : request.score();
                rate(c, actor, score, request.comment());
                ObjectNode rated = ((ObjectNode) payload.deepCopy()).put("score", score);
                cards.update(card.id(), CardState.ACTED, rated, actor, action, "{\"score\":" + score + "}");
            }
            default -> throw new BusinessException(ErrorCode.CHAT_CARD_ACTION_NOT_ALLOWED);
        }
        return views.message(messages.findById(card.id(), Audience.CUSTOMER).orElseThrow());
    }

    /**
     * Sales act on a card of a conversation they are in charge of: draw up a DRAFT quote from a quote request (16 §4.2,
     * BR-11; 14 BR-22) - its SKUs, the cartons asked as a suggestion, the delivery date asked - once every design on
     * it is approved. Drawing it up and closing the request are the order module's {@link QuotesFromRequests}, the
     * operation the back office's request inbox calls too, so the two cannot drift; this adds the chat's own checks
     * before it (the conversation, who is in charge, the card offering the action) and its own error codes, which the
     * chat's screen matches on, and then {@link QuoteRequestAnswers} shows the quote on the card and attaches it to
     * the conversation, so the quote's card lands here when Sales send it. A request answered already from the inbox
     * answers that quote here too.
     *
     * <p>Only a project's request is quoted. A card of a request asked on a single design - before quotes were asked
     * per project only - names a request that no longer exists; the migration closed those cards, and this refuses
     * one still reached (a stale screen, a card the migration missed) as a closed request, before any other check,
     * so it reads the same whether the card is open or closed.</p>
     *
     * @throws BusinessException {@code DESIGN_QUOTE_REQUEST_CLOSED} for a single design's request card;
     *         {@code CHAT_CARD_ACTION_NOT_ALLOWED} for the customer's actions (BR-10, BR-11), a card no longer open or
     *         a request closed without a quote; {@code CHAT_DESIGN_NOT_APPROVED} while a design waits for review;
     *         {@code CHAT_NOT_ASSIGNEE}
     */
    public ChatMessageView staffAct(CurrentUser user, UUID conversationId, UUID messageId, Action request) {
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        ChatMessage card = cardOf(c, messageId, Audience.STAFF);
        JsonNode payload = cards.readPayload(card.card().payloadJson());
        if (card.card().kind() == CardKind.QUOTE_REQUEST && !"PROJECT".equals(payload.path("scope").asText())) {
            // Checked first: requireOffered would refuse such a card too (it offers nothing), but as "not available"
            // when closed and "design not approved" when open - neither says why.
            throw new BusinessException(ErrorCode.DESIGN_QUOTE_REQUEST_CLOSED,
                    "A quote is asked per project only: this design's request is closed")
                    .localized("refusal.design.requestNotOpen");
        }
        String action = requireOffered(card, request, false);
        c.requireInCharge(staff, false);
        if (!CardActions.CREATE_QUOTE.equals(action) || card.card().kind() != CardKind.QUOTE_REQUEST) {
            throw new BusinessException(ErrorCode.CHAT_CARD_ACTION_NOT_ALLOWED);
        }
        QuotesFromRequests.Drawn quote;
        try {
            quote = fromRequests.draw(user, QuotesFromRequests.Scope.PROJECT, uuid(payload, "requestId"));
        } catch (BusinessException refused) {
            throw onTheCard(refused);
        }
        if (!quote.customerId().equals(c.customerId())) {
            // BR-02: the quote is the request's customer's; a card about another customer's request draws up nothing.
            throw new BusinessException(ErrorCode.CHAT_CARD_ACTION_NOT_ALLOWED);
        }
        answers.answer(c, card, quote.quoteId(), quote.quoteNumber(), staff);
        return views.message(messages.findById(card.id(), Audience.STAFF).orElseThrow());
    }

    /**
     * The card's own words for the request's refusals: the chat's screen matches on {@code CHAT_DESIGN_NOT_APPROVED},
     * and a request gone or closed is an action the card no longer offers. The quote's own refusals pass through.
     */
    private static BusinessException onTheCard(BusinessException refused) {
        return switch (refused.errorCode()) {
            case DESIGN_NOT_APPROVED -> new BusinessException(ErrorCode.CHAT_DESIGN_NOT_APPROVED);
            case DESIGN_QUOTE_REQUEST_CLOSED -> new BusinessException(ErrorCode.CHAT_CARD_ACTION_NOT_ALLOWED,
                    "The quote request is closed").localized("refusal.chat.requestClosed");
            case NOT_FOUND -> new BusinessException(ErrorCode.CHAT_CARD_ACTION_NOT_ALLOWED);
            default -> refused;
        };
    }

    /**
     * Sales send the transfer details of one of the customer's installments (16 §4.4 steps 9-10, BR-06): the system
     * draws the card - the company's account from configuration, the amount and content from the installment -
     * {@code reminder} marking it as a reminder of an overdue one. There is no other way to send an account number.
     *
     * <p>The card goes where the contract's cards go (design §7.0, audit round 2 C2): the conversation of the
     * contract's project, opened if none is, else the general one - not whichever conversation Sales happen to have
     * open, so a project's money talk never lands in another project's thread. Its payload names the project. The
     * view returned carries the conversation it landed in. Lock order as every card: {@code chat-open:<customer>} then
     * that conversation (the one Sales act from is read, not locked).</p>
     *
     * @throws BusinessException {@code CHAT_CONTEXT_NOT_FOUND} for an installment that is not the conversation's
     *         customer's (BR-02); {@code CHAT_CARD_ACTION_NOT_ALLOWED} for one paid or cancelled
     */
    public ChatMessageView sendTransferDetails(CurrentUser user, UUID conversationId, UUID installmentId,
                                               boolean reminder) {
        Actor staff = callers.staff(user);
        Conversation c = access.requireReadable(user, conversationId);
        c.requireInCharge(staff, false);
        CustomerInstallments.Transfer transfer = installments.transfer(installmentId)
                .filter(t -> t.customerId().equals(c.customerId()))
                .orElseThrow(() -> new BusinessException(ErrorCode.CHAT_CONTEXT_NOT_FOUND));
        if (transfer.outstanding().signum() <= 0 || "CANCELLED".equals(transfer.status())
                || "PAID".equals(transfer.status())) {
            throw new BusinessException(ErrorCode.CHAT_CARD_ACTION_NOT_ALLOWED, "Installment %s owes nothing"
                    .formatted(transfer.transferReference()))
                    .localized("refusal.chat.nothingOwed", transfer.transferReference());
        }
        List<ContextRef> related = transfer.orderId() == null ? List.of()
                : List.of(new ContextRef(ContextKind.ORDER, transfer.orderId()));
        UUID posted = cards.post(new ChatCards.NewCard(c.customerId(),
                new ContextRef(ContextKind.CONTRACT, transfer.contractId()), related,
                reminder ? CardKind.PAYMENT_REMINDER : CardKind.PAYMENT_INFO, documents.transferPayload(transfer,
                reminder), (reminder ? "Nhắc thanh toán " : "Thông tin chuyển khoản ") + transfer.transferReference(),
                staff.userId(), false)).messageId();
        return views.message(messages.findById(posted, Audience.STAFF).orElseThrow());
    }

    /** The customer's rating (CSAT), on the survey card or straight on the conversation; once. */
    void rate(Conversation c, Actor customer, int score, String comment) {
        UUID agent = c.assignedAgentId();
        c.rate(customer, score, comment, clock.instant());
        writer.save(c, agent);
    }

    private ChatMessage cardOf(Conversation c, UUID messageId, Audience audience) {
        return messages.findById(messageId, audience)
                .filter(m -> m.kind() == MessageKind.CARD && m.conversationId().equals(c.id()))
                .orElseThrow(() -> new BusinessException(ErrorCode.CHAT_MESSAGE_NOT_FOUND));
    }

    /** The action named, when the card offers it to this side now. */
    private String requireOffered(ChatMessage card, Action request, boolean customer) {
        String action = request == null || request.action() == null ? "" : request.action().strip()
                .toUpperCase(java.util.Locale.ROOT);
        if (customer != CUSTOMER_ACTIONS.contains(action)) {
            throw new BusinessException(ErrorCode.CHAT_CARD_ACTION_NOT_ALLOWED, customer
                    ? "This is the staff's to do" : "This is the customer's to do on the card (16 BR-10, BR-11)")
                    .localized(customer ? "refusal.chat.staffAction" : "refusal.chat.customerAction");
        }
        com.fasterxml.jackson.databind.JsonNode payload = cards.readPayload(card.card().payloadJson());
        CardActions.Available offered = CardActions.of(card.card().kind(), card.card().state(), payload);
        if (!(customer ? offered.customer() : offered.staff()).contains(action)) {
            if (card.card().kind() == CardKind.QUOTE_REQUEST && card.card().state() == CardState.OPEN
                    && CardActions.CREATE_QUOTE.equals(action)) {
                if (payload != null && "PENDING".equals(payload.path("merge").path("state").asText())) {
                    // G7: the customer's merge ask is Sales' to answer first, not a design to approve.
                    throw new BusinessException(ErrorCode.CHAT_CARD_ACTION_NOT_ALLOWED,
                            "The customer asked to merge this request into a quote: answer the ask first")
                            .localized("refusal.chat.mergeAskPending");
                }
                throw new BusinessException(ErrorCode.CHAT_DESIGN_NOT_APPROVED);
            }
            throw new BusinessException(ErrorCode.CHAT_CARD_ACTION_NOT_ALLOWED);
        }
        return action;
    }

    private static String required(String text, String why, String key) {
        if (text == null || text.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, why).localized(key);
        }
        return text.strip();
    }

    private static UUID uuid(JsonNode payload, String field) {
        String value = payload.path(field).asText(null);
        if (value == null || value.isBlank()) {
            throw new BusinessException(ErrorCode.CHAT_CARD_ACTION_NOT_ALLOWED);
        }
        return UUID.fromString(value);
    }
}
