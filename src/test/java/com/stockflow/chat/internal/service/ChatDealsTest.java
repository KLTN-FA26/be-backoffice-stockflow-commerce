package com.stockflow.chat.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.DealTag;
import com.stockflow.chat.internal.domain.Visibility;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.SalesDeals;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Chat by deal, option A: the deal of a card read off its payload, the deal a client names checked against the
 * conversation, the thread a new message takes, how a deal is shown to each side, and the message rules (a reply, a
 * tag set once).
 */
class ChatDealsTest {

    private static final Instant NOW = Instant.parse("2026-12-05T03:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final UUID customer = UUID.randomUUID();
    private final UUID project = UUID.randomUUID();
    private final SalesDeals salesDeals = mock(SalesDeals.class);
    private final ChatMessageRepository messages = mock(ChatMessageRepository.class);
    private final ChatDeals deals = new ChatDeals(salesDeals, messages);
    private final Conversation conversation = Conversation.open(UUID.randomUUID(), customer, null, null,
            Actor.customer(UUID.randomUUID()), null, NOW, Conversation.Due.NONE, project);

    private SalesDeals.Deal deal(UUID owner, UUID inProject, String quoteStatus, boolean quoteSeen, String orderStatus) {
        UUID quote = UUID.randomUUID();
        UUID order = orderStatus == null ? null : UUID.randomUUID();
        return new SalesDeals.Deal(quote, owner, inProject, quote, "QT-1", quoteStatus, false, quoteSeen, order,
                order == null ? null : "SO-1", orderStatus, BigDecimal.TEN, "VND", NOW);
    }

    private void known(SalesDeals.Deal deal, UUID... asked) {
        for (UUID id : asked) {
            when(salesDeals.ofDocuments(Set.of(id))).thenReturn(Map.of(id, deal));
        }
    }

    @Test
    @DisplayName("a card's deal: its quote first, then the quote a request was merged into, then its order or sample "
            + "round's order; a survey and an open request name none")
    void documentOfEachCard() throws Exception {
        UUID quote = UUID.randomUUID();
        UUID order = UUID.randomUUID();
        UUID merged = UUID.randomUUID();
        assertThat(ChatDeals.documentOf(CardKind.QUOTE, JSON.readTree("{\"quoteId\":\"" + quote + "\",\"orderId\":\""
                + order + "\"}"))).contains(quote);
        assertThat(ChatDeals.documentOf(CardKind.QUOTE_REQUEST, JSON.readTree("{\"requestId\":\"" + UUID.randomUUID()
                + "\"}"))).isEmpty();
        assertThat(ChatDeals.documentOf(CardKind.QUOTE_REQUEST, JSON.readTree("{\"merge\":{\"state\":\"ABSORBED\","
                + "\"quoteId\":\"" + merged + "\"}}"))).contains(merged);
        assertThat(ChatDeals.documentOf(CardKind.QUOTE_REQUEST, JSON.readTree("{\"merge\":{\"state\":\"PENDING\","
                + "\"quoteId\":\"" + merged + "\"}}"))).as("a merge only asked is no deal yet").isEmpty();
        assertThat(ChatDeals.documentOf(CardKind.ORDER_STATUS, JSON.readTree("{\"orderId\":\"" + order + "\"}")))
                .contains(order);
        assertThat(ChatDeals.documentOf(CardKind.SAMPLE_APPROVAL, JSON.readTree("{\"salesOrderId\":\"" + order + "\"}")))
                .contains(order);
        assertThat(ChatDeals.documentOf(CardKind.CSAT_SURVEY, JSON.readTree("{\"orderId\":\"" + order + "\"}")))
                .isEmpty();
        assertThat(ChatDeals.documentOf(CardKind.ORDER_STATUS, JSON.readTree("{\"orderId\":\"not-an-id\"}")))
                .isEmpty();
    }

    @Test
    @DisplayName("a card of another customer's document gets no deal; one of the customer's gets the deal's key")
    void cardOfTheCustomer() throws Exception {
        SalesDeals.Deal mine = deal(customer, project, "SENT", true, "CONFIRMED");
        known(mine, mine.orderId());
        assertThat(deals.ofCard(CardKind.ORDER_STATUS, JSON.readTree("{\"orderId\":\"" + mine.orderId() + "\"}"),
                customer)).isEqualTo(DealTag.ofQuote(mine.key()));
        assertThat(deals.ofCard(CardKind.ORDER_STATUS, JSON.readTree("{\"orderId\":\"" + mine.orderId() + "\"}"),
                UUID.randomUUID())).isNull();
    }

    @Test
    @DisplayName("a named deal is the conversation's customer's and project's, and for the customer one they see; "
            + "anything else - another customer's, another project's, a draft, not an id - is CHAT_DEAL_NOT_FOUND")
    void requireANamedDeal() {
        SalesDeals.Deal mine = deal(customer, project, "SENT", true, null);
        SalesDeals.Deal others = deal(UUID.randomUUID(), project, "SENT", true, null);
        SalesDeals.Deal elsewhere = deal(customer, UUID.randomUUID(), "SENT", true, null);
        SalesDeals.Deal draft = deal(customer, project, "DRAFT", false, null);
        known(mine, mine.key());
        known(others, others.key());
        known(elsewhere, elsewhere.key());
        known(draft, draft.key());

        assertThat(deals.require(conversation, mine.key().toString(), true, true)).isEqualTo(DealTag.ofQuote(mine.key()));
        assertThat(deals.require(conversation, " design ", true, true)).isEqualTo(DealTag.DESIGN);
        assertThat(deals.require(conversation, "  ", true, true)).isNull();
        assertThat(deals.require(conversation, draft.key().toString(), false, true)).as("staff see a draft's deal")
                .isEqualTo(DealTag.ofQuote(draft.key()));
        assertThat(deals.require(conversation, elsewhere.key().toString(), false, false))
                .as("a filter may name a deal of another project").isEqualTo(DealTag.ofQuote(elsewhere.key()));
        for (String refused : List.of(others.key().toString(), elsewhere.key().toString(), "QT-1",
                UUID.randomUUID().toString())) {
            assertThatThrownBy(() -> deals.require(conversation, refused, false, true))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.CHAT_DEAL_NOT_FOUND));
        }
        assertThatThrownBy(() -> deals.require(conversation, draft.key().toString(), true, true))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.CHAT_DEAL_NOT_FOUND));
    }

    @Test
    @DisplayName("a reply takes the deal of the message it quotes, over the deal named; a quoted message of no deal "
            + "leaves the named one; a message of another conversation is not found")
    void replyInheritsTheDeal() {
        SalesDeals.Deal named = deal(customer, project, "SENT", true, null);
        known(named, named.key());
        DealTag quotedDeal = DealTag.ofQuote(UUID.randomUUID());
        ChatMessage tagged = text(conversation.id()).inThread(null, quotedDeal);
        ChatMessage plain = text(conversation.id());
        ChatMessage elsewhere = text(UUID.randomUUID());
        when(messages.findById(any(), any())).thenReturn(Optional.empty());
        when(messages.findById(tagged.id(), com.stockflow.chat.internal.domain.Audience.CUSTOMER))
                .thenReturn(Optional.of(tagged));
        when(messages.findById(plain.id(), com.stockflow.chat.internal.domain.Audience.CUSTOMER))
                .thenReturn(Optional.of(plain));
        when(messages.findById(elsewhere.id(), com.stockflow.chat.internal.domain.Audience.CUSTOMER))
                .thenReturn(Optional.of(elsewhere));

        var audience = com.stockflow.chat.internal.domain.Audience.CUSTOMER;
        assertThat(deals.thread(conversation, audience, tagged.id(), named.key().toString()).tag())
                .isEqualTo(quotedDeal);
        assertThat(deals.thread(conversation, audience, plain.id(), named.key().toString()).tag())
                .isEqualTo(DealTag.ofQuote(named.key()));
        assertThat(deals.thread(conversation, audience, null, null)).isSameAs(ChatDeals.Thread.NONE);
        assertThatThrownBy(() -> deals.thread(conversation, audience, elsewhere.id(), null))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.CHAT_MESSAGE_NOT_FOUND));
        assertThatThrownBy(() -> deals.thread(conversation, audience, UUID.randomUUID(), null))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.CHAT_MESSAGE_NOT_FOUND));

        ChatMessage reply = deals.thread(conversation, audience, tagged.id(), null).place(text(conversation.id()));
        assertThat(reply.replyToId()).isEqualTo(tagged.id());
        assertThat(reply.deal()).isEqualTo(quotedDeal);
    }

    @Test
    @DisplayName("the customer sees a deal's numbers only once they were sent them, and a deal never sent not at all; "
            + "the staff see everything; the design topic has no documents")
    void viewsBySide() {
        SalesDeals.Deal sent = deal(customer, project, "SENT", true, "DRAFT");
        assertThat(ChatDeals.view(sent, true).label()).isEqualTo("QT-1");
        assertThat(ChatDeals.view(sent, true).orderId()).isNull();
        assertThat(ChatDeals.view(sent, false).label()).isEqualTo("QT-1 · SO-1");
        assertThat(ChatDeals.view(deal(customer, project, "DRAFT", false, null), true)).isNull();
        assertThat(ChatDeals.view(deal(customer, project, "DRAFT", false, null), false).quoteNumber())
                .isEqualTo("QT-1");
        assertThat(ChatDeals.designView().key()).isEqualTo("DESIGN");
        assertThat(ChatDeals.designView().design()).isTrue();
    }

    @Test
    @DisplayName("a note is never quoted where the customer reads; a system line takes no thread; a tag is the staff's, "
            + "set once, on a person's message not deleted; a card's deal is set once")
    void messageRules() {
        UUID id = conversation.id();
        Actor agent = Actor.agent(UUID.randomUUID(), false);
        ChatMessage note = ChatMessage.internalNote(UUID.randomUUID(), id, 1, agent, "noi bo", Set.of(), null, null,
                NOW);
        assertThat(note.visibility()).isEqualTo(Visibility.STAFF);
        assertThatThrownBy(() -> text(id).inThread(note, null))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
        assertThat(ChatMessage.internalNote(UUID.randomUUID(), id, 2, agent, "tiep", Set.of(), null, null, NOW)
                .inThread(note, null).replyToId()).as("a note quotes a note").isEqualTo(note.id());
        ChatMessage system = ChatMessage.system(UUID.randomUUID(), id, 3, "he thong", Visibility.CUSTOMER, null, NOW);
        assertThatThrownBy(() -> system.inThread(null, DealTag.DESIGN)).isInstanceOf(IllegalArgumentException.class);

        DealTag tag = DealTag.ofQuote(UUID.randomUUID());
        ChatMessage plain = text(id);
        assertThat(plain.tagged(tag, agent).deal()).isEqualTo(tag);
        assertThatThrownBy(() -> plain.tagged(tag, Actor.customer(UUID.randomUUID())))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> plain.tagged(tag, agent).tagged(DealTag.DESIGN, agent))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.CHAT_MESSAGE_ALREADY_TAGGED));
        assertThatThrownBy(() -> system.tagged(tag, agent))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));

        ChatMessage card = ChatMessage.card(UUID.randomUUID(), id, 4, Actor.system(), CardKind.QUOTE, "{}", null,
                null, NOW);
        ChatMessage carded = card.withCardDeal(tag);
        assertThat(carded.deal()).isEqualTo(tag);
        assertThat(carded.withCardDeal(DealTag.ofQuote(UUID.randomUUID())).deal()).as("set once").isEqualTo(tag);
        assertThat(plain.withCardDeal(tag).deal()).as("only a card").isNull();
        assertThatThrownBy(() -> new DealTag(UUID.randomUUID(), UUID.randomUUID(), false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(DealTag.of(null, null, false)).isNull();
    }

    private ChatMessage text(UUID conversationId) {
        return ChatMessage.text(UUID.randomUUID(), conversationId, 10, Actor.customer(UUID.randomUUID()), "Hoi gia",
                null, null, NOW);
    }
}
