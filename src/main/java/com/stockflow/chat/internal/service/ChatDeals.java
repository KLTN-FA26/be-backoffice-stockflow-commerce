package com.stockflow.chat.internal.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockflow.chat.internal.domain.Audience;
import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.DealTag;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.SalesDeals;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Which deal a message belongs to (chat by deal, option A of 2026-12-05): a card's, read off the document it shows; a
 * typed message's, inherited from the message it quotes or named by the sender; and how a deal is shown to a reader.
 *
 * <p><b>The deal's key</b> is {@code order :: api} {@link SalesDeals}': its standard quote's id, or the id of an order no
 * standard quote became. It does not move when a quote becomes an order, so a message tagged while the deal was only a
 * quote stays in it. A client may name a deal by its key or by the id of any quote (a supplement) or order of it; the
 * key is what is stored and shown.</p>
 *
 * <p><b>Whose a deal is.</b> A deal named by the sender must be the conversation's customer's and of the conversation's
 * own design project - the general conversation's, of no project - since a project's documents and their cards meet in
 * its conversation (design §7.0); for the customer, one they may see ({@link SalesDeals.Deal#seenByCustomer}). Anything
 * else is {@code CHAT_DEAL_NOT_FOUND}, the one answer for a deal that does not exist and one that is not theirs. A card's
 * deal is the document's own and is not judged against the project: the card is where its document's cards go.</p>
 *
 * <p>Read only, and only plain reads of the order module: called after the conversation's lock on a write, as any
 * order read (lock order in {@code chat/package-info.java}).</p>
 */
@Component
public class ChatDeals {

    private final SalesDeals deals;
    private final ChatMessageRepository messages;

    public ChatDeals(SalesDeals deals, ChatMessageRepository messages) {
        this.deals = deals;
        this.messages = messages;
    }

    /**
     * The document a card's payload names that is a quote or an order of a deal - the rule the migration's back-fill
     * ({@code V20270320000100}) states again in SQL: the card's quote first ({@code quoteId}: a quote card, a quote
     * request answered with a quote), then the quote a request was merged into ({@code merge.quoteId} once
     * {@code ABSORBED}), then its order ({@code orderId}; a sample round's {@code salesOrderId}). A satisfaction survey
     * names none; a quote request still open names none until it is answered.
     */
    static Optional<UUID> documentOf(CardKind kind, JsonNode payload) {
        if (kind == CardKind.CSAT_SURVEY || payload == null) {
            return Optional.empty();
        }
        UUID quote = uuid(payload.path("quoteId"));
        if (quote != null) {
            return Optional.of(quote);
        }
        JsonNode merge = payload.path("merge");
        if ("ABSORBED".equals(merge.path("state").asText(null)) && uuid(merge.path("quoteId")) != null) {
            return Optional.of(uuid(merge.path("quoteId")));
        }
        UUID order = uuid(payload.path("orderId"));
        return Optional.ofNullable(order != null ? order : uuid(payload.path("salesOrderId")));
    }

    /** A card's deal, when its payload names a document of a deal of {@code customerId}; null otherwise. */
    public DealTag ofCard(CardKind kind, JsonNode payload, UUID customerId) {
        Optional<UUID> document = documentOf(kind, payload);
        if (document.isEmpty()) {
            return null;
        }
        SalesDeals.Deal deal = deals.ofDocuments(Set.of(document.get())).get(document.get());
        return deal == null || !Objects.equals(deal.customerId(), customerId) ? null : tagOf(deal);
    }

    /**
     * The deal (or the design topic) a client names, checked against the conversation as described on the class.
     *
     * @param given       the deal's key, the id of a quote or an order of it, or {@link DealTag#DESIGN_KEY}; null or
     *                    blank for none
     * @param forCustomer the customer names it: only a deal they may see
     * @param sameProject the deal must be of the conversation's project (a message tagged with it); false for a
     *                    filter, which may name any deal of the customer that has messages here
     * @return null for none
     * @throws BusinessException {@code CHAT_DEAL_NOT_FOUND}
     */
    public DealTag require(Conversation c, String given, boolean forCustomer, boolean sameProject) {
        if (given == null || given.isBlank()) {
            return null;
        }
        String key = given.strip();
        if (DealTag.DESIGN_KEY.equalsIgnoreCase(key)) {
            return DealTag.DESIGN;
        }
        UUID id;
        try {
            id = UUID.fromString(key);
        } catch (IllegalArgumentException notAKey) {
            throw new BusinessException(ErrorCode.CHAT_DEAL_NOT_FOUND);
        }
        SalesDeals.Deal deal = deals.ofDocuments(Set.of(id)).get(id);
        if (deal == null || !Objects.equals(deal.customerId(), c.customerId())
                || (sameProject && !Objects.equals(deal.projectId(), c.projectId()))
                || (forCustomer && !deal.seenByCustomer())) {
            throw new BusinessException(ErrorCode.CHAT_DEAL_NOT_FOUND);
        }
        return tagOf(deal);
    }

    /**
     * Whether a message of {@code tag} may stand in {@code c} as a message named with it would: the design topic always;
     * a deal of the conversation's customer and project. A copy Sales move into a project's conversation keeps its deal
     * only then ({@link ChatMessageMoves}).
     */
    public boolean belongsTo(Conversation c, DealTag tag) {
        if (tag == null || tag.design()) {
            return tag != null;
        }
        SalesDeals.Deal deal = deals.ofDocuments(Set.of(tag.dealKey())).get(tag.dealKey());
        return deal != null && Objects.equals(deal.customerId(), c.customerId())
                && Objects.equals(deal.projectId(), c.projectId());
    }

    /** Where a new message stands in the thread: the message it quotes and the deal it belongs to. */
    public record Thread(ChatMessage quoted, DealTag tag) {

        public static final Thread NONE = new Thread(null, null);

        /** {@code message} in this place of the thread. */
        public ChatMessage place(ChatMessage message) {
            return message.inThread(quoted, tag);
        }
    }

    /**
     * The thread a new message of {@code c} takes: the message it quotes ({@code replyToId}, one of {@code c} the writer
     * sees), whose deal it takes when that one has a deal; otherwise the deal the writer names ({@link #require}).
     *
     * @param writer what the writer sees of the conversation: a customer quotes no note
     * @throws BusinessException {@code CHAT_MESSAGE_NOT_FOUND} for a quoted message not of {@code c} or not seen by the
     *                           writer; {@code CHAT_DEAL_NOT_FOUND}
     */
    public Thread thread(Conversation c, Audience writer, UUID replyToId, String deal) {
        ChatMessage quoted = replyToId == null ? null : messages.findById(replyToId, writer)
                .filter(m -> m.conversationId().equals(c.id()))
                .orElseThrow(() -> new BusinessException(ErrorCode.CHAT_MESSAGE_NOT_FOUND));
        DealTag tag = quoted != null && quoted.deal() != null ? quoted.deal()
                : require(c, deal, writer == Audience.CUSTOMER, true);
        return quoted == null && tag == null ? Thread.NONE : new Thread(quoted, tag);
    }

    /**
     * The deals of {@code tags} as a reader sees them, by tag, in one read of the order module. For the customer, the
     * numbers they may not see are left out, and a deal they may not see at all is not a key.
     */
    public Map<DealTag, ChatMessageView.Deal> views(Collection<DealTag> tags, boolean forCustomer) {
        Set<UUID> keys = tags.stream().filter(Objects::nonNull).filter(t -> !t.design()).map(DealTag::dealKey)
                .collect(Collectors.toSet());
        Map<UUID, SalesDeals.Deal> found = keys.isEmpty() ? Map.of() : deals.ofDocuments(keys);
        Map<DealTag, ChatMessageView.Deal> views = new HashMap<>();
        for (DealTag tag : tags) {
            if (tag == null || views.containsKey(tag)) {
                continue;
            }
            ChatMessageView.Deal view = tag.design() ? designView() : view(found.get(tag.dealKey()), forCustomer);
            if (view != null) {
                views.put(tag, view);
            }
        }
        return views;
    }

    /** The design topic's view: no documents; its label is the client's to word. */
    static ChatMessageView.Deal designView() {
        return new ChatMessageView.Deal(DealTag.DESIGN_KEY, true, null, null, null, null, null);
    }

    /** A deal as a reader sees it; null when the customer may not see it, or there is none. */
    static ChatMessageView.Deal view(SalesDeals.Deal deal, boolean forCustomer) {
        if (deal == null || (forCustomer && !deal.seenByCustomer())) {
            return null;
        }
        boolean quoteShown = deal.quoteId() != null && (!forCustomer || deal.quoteSeenByCustomer());
        boolean orderShown = deal.orderId() != null && (!forCustomer || deal.orderSeenByCustomer());
        String quoteNumber = quoteShown ? deal.quoteNumber() : null;
        String orderNumber = orderShown ? deal.orderNumber() : null;
        String label = java.util.stream.Stream.of(quoteNumber, orderNumber).filter(Objects::nonNull)
                .collect(Collectors.joining(" · "));
        return new ChatMessageView.Deal(deal.key().toString(), false, label.isEmpty() ? null : label,
                quoteShown ? deal.quoteId() : null, quoteNumber, orderShown ? deal.orderId() : null, orderNumber);
    }

    /** The tag of a deal: its standard quote, or its order when it has none. */
    static DealTag tagOf(SalesDeals.Deal deal) {
        return deal.quoteId() != null ? DealTag.ofQuote(deal.quoteId()) : DealTag.ofOrder(deal.orderId());
    }

    private static UUID uuid(JsonNode node) {
        String text = node == null || node.isNull() || node.isMissingNode() ? null : node.asText(null);
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException notAnId) {
            return null;
        }
    }
}
