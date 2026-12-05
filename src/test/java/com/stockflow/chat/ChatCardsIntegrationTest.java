package com.stockflow.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.CardState;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.chat.internal.service.ChatCards;
import com.stockflow.chat.internal.service.ChatLifecycle;
import com.stockflow.chat.internal.service.ConversationWriter;
import com.stockflow.chat.internal.service.DocumentCards;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.QuoteStatusChanged;
import com.stockflow.contracts.ShipmentStatusChanged;
import com.stockflow.design.api.QuoteRequests;
import com.stockflow.order.api.QuoteCards;
import com.stockflow.order.api.SampleRoundCards;
import com.stockflow.payment.api.CustomerInstallments;
import com.stockflow.support.DemoData;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Package 3's cards over HTTP with the real security chain and database (kltn-docs 16 §3 Output, BR-01, BR-03, BR-06,
 * BR-10, BR-11; TC-F13-01, TC-F13-02). The documents' own modules are stood in for by their {@code api}
 * ({@link QuoteCards}, {@link QuoteRequests}, {@link SampleRoundCards}, {@link CustomerInstallments}) - what is under
 * test is that the chat calls them, on behalf of the right person, and shows and logs what they answer. The cards are
 * drawn by calling {@link DocumentCards} as the event listeners do, so nothing waits on an async thread.
 */
@SecuredIntegrationTest
class ChatCardsIntegrationTest {

    private static final String MINE = "/api/v1/chat/me/conversations";
    private static final String STAFF = "/api/v1/chat/conversations";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @MockitoBean QuoteCards quotes;
    @MockitoBean QuoteRequests quoteRequests;
    @MockitoBean SampleRoundCards samples;
    @MockitoBean CustomerInstallments installments;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired DocumentCards documentCards;
    @Autowired ChatCards cards;
    @Autowired ChatLifecycle lifecycle;
    @Autowired ConversationWriter writer;
    @Autowired ConversationRepository conversations;

    private SecuredMvc http;
    private Portal alice;
    private Portal bob;
    private UUID sales;

    private record Portal(UUID customer, UUID account) {
    }

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures people = new StaffFixtures(jdbc, tx, entityManager);
        alice = portal(people);
        bob = portal(people);
        sales = people.staff("SALES_STAFF");
        // The draw reads a project's request under its lock (12 BR-25): the same request as the card's.
        when(quoteRequests.lockProjectRequest(any())).thenAnswer(call -> quoteRequests.projectRequest(
                call.getArgument(0)));
    }

    @Test
    @DisplayName("TC-F13-02: a quote request card is the system's; Sales draw up a quote from it only once every design "
            + "on it is approved")
    void quoteRequestCard() throws Exception {
        UUID project = project(alice);
        UUID design = design(alice);
        UUID requestId = Identifiers.newId();
        when(quoteRequests.projectRequest(requestId)).thenReturn(Optional.of(oneLine(requestId, project, design,
                alice, "PENDING_REVIEW", null)));
        documentCards.projectQuoteRequested(requestId);
        documentCards.projectQuoteRequested(requestId);

        List<Map<String, Object>> posted = jdbc.queryForList("SELECT id, conversation_id, sender_type, sender_id,"
                + " card_state FROM chat.message WHERE card_kind = 'QUOTE_REQUEST' AND conversation_id IN"
                + " (SELECT id FROM chat.conversation WHERE customer_id = ?)", alice.customer());
        assertThat(posted).as("one card however often the event comes").hasSize(1);
        assertThat(posted.get(0).get("sender_type")).as("BR-11: system-generated").isEqualTo("SYSTEM");
        assertThat(posted.get(0).get("sender_id")).isNull();
        UUID conversation = (UUID) posted.get(0).get("conversation_id");
        UUID card = (UUID) posted.get(0).get("id");
        assertThat(jdbc.queryForObject("SELECT first_response_due_at IS NOT NULL FROM chat.conversation WHERE id = ?",
                Boolean.class, conversation)).as("a quote request asks Sales: the clock runs").isTrue();
        claim(sales, conversation);

        // The design waits for review: Sales cannot quote it yet.
        cardAction(Role.SALES_STAFF, sales, conversation, card, "{\"action\":\"CREATE_QUOTE\"}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("CHAT_DESIGN_NOT_APPROVED"));
        verify(quotes, never()).draft(any(), any());

        // Approved (the design module's decision): the card follows, and Sales draw up the draft from it.
        when(quoteRequests.projectRequest(requestId)).thenReturn(Optional.of(oneLine(requestId, project, design,
                alice, "APPROVED", "ACME-CUP-01")));
        when(quoteRequests.openProjectRequestsOf(design)).thenReturn(List.of(requestId));
        documentCards.designChanged(design);
        UUID quote = quoteRow(alice);
        when(quotes.draft(any(), any())).thenReturn(quoteCard(quote, alice, "DRAFT", 1));
        String acted = body(cardAction(Role.SALES_STAFF, sales, conversation, card,
                "{\"action\":\"CREATE_QUOTE\"}").andExpect(status().isOk()));
        JsonNode view = json.readTree(acted).path("data").path("card");
        assertThat(view.path("state").asText()).isEqualTo("ACTED");
        assertThat(view.path("payload").path("quoteId").asText()).isEqualTo(quote.toString());
        ArgumentCaptor<QuoteCards.Draft> drafted = ArgumentCaptor.forClass(QuoteCards.Draft.class);
        verify(quotes).draft(any(), drafted.capture());
        assertThat(drafted.getValue().requestId()).as("a retried click, or the request inbox, draws up the same quote")
                .isEqualTo(draftId("PROJECT", requestId));
        assertThat(drafted.getValue().customerId()).isEqualTo(alice.customer());
        assertThat(drafted.getValue().lines()).containsExactly(new QuoteCards.DraftLine("ACME-CUP-01", 40));
        assertThat(drafted.getValue().requestedDeliveryDate()).isEqualTo(LocalDate.now().plusDays(30));
        verify(quoteRequests).closeProject(requestId, sales);
        assertThat(log(conversation)).contains("CARD_SENT", "CARD_ACTION");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation_context WHERE conversation_id = ?"
                + " AND quote_id = ?", Long.class, conversation, quote)).as("the quote's card will land here").isEqualTo(1L);

        // The customer has no such action; nor is there an endpoint that posts this card from a person.
        cardAction(null, alice.account(), conversation, card, "{\"action\":\"CREATE_QUOTE\"}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("CHAT_CARD_ACTION_NOT_ALLOWED"));
    }

    @Test
    @DisplayName("AUTH-2: a supervisor who took the conversation over (CHAT-HOP-DONG D6.3) but lacks "
            + "sales-quotes:CREATE draws up nothing from the card -> 403; the request stays open")
    void quoteRequestCardNeedsQuoteCreate() throws Exception {
        UUID project = project(alice);
        UUID requestId = Identifiers.newId();
        when(quoteRequests.projectRequest(requestId)).thenReturn(Optional.of(oneLine(requestId, project,
                design(alice), alice, "APPROVED", "ACME-CUP-01")));
        documentCards.projectQuoteRequested(requestId);
        Map<String, Object> posted = jdbc.queryForMap("SELECT id, conversation_id FROM chat.message WHERE"
                + " card_kind = 'QUOTE_REQUEST' AND card_payload ->> 'requestId' = ?", requestId.toString());
        UUID conversation = (UUID) posted.get("conversation_id");
        claim(sales, conversation);
        UUID manager = new StaffFixtures(jdbc, tx, entityManager).staff("SALES_MANAGER");
        // 16 BR-12 (D6.3): a supervisor acts towards the customer once they have it - "Tiếp quản".
        cardAction(Role.SALES_MANAGER, manager, conversation, (UUID) posted.get("id"), "{\"action\":\"CREATE_QUOTE\"}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("CHAT_NOT_ASSIGNEE"));
        http.asRole(Role.SALES_MANAGER, manager, post(STAFF + "/" + conversation + "/assignment")
                .contentType(MediaType.APPLICATION_JSON).content("{\"agentId\":\"" + manager + "\"}"))
                .andExpect(status().isOk());

        cardAction(Role.SALES_MANAGER, manager, conversation, (UUID) posted.get("id"), "{\"action\":\"CREATE_QUOTE\"}")
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.errorCode").value("FORBIDDEN"));
        verify(quotes, never()).draft(any(), any());
        verify(quoteRequests, never()).closeProject(any(), any());
    }

    @Test
    @DisplayName("owner decision 2026-12-01: an old card of a single design's request (scope DESIGN), still open, draws "
            + "up nothing -> 409 DESIGN_QUOTE_REQUEST_CLOSED")
    void anOldCardOfADesignsRequestDrawsUpNothing() throws Exception {
        UUID conversation = openAsCustomer(alice, "Bao gia coc giay");
        UUID card = systemCard(conversation, CardKind.QUOTE_REQUEST, "{\"scope\":\"DESIGN\",\"requestId\":\""
                + Identifiers.newId() + "\",\"designId\":\"" + design(alice) + "\",\"requestStatus\":\"OPEN\","
                + "\"cartons\":40}");
        claim(sales, conversation);

        cardAction(Role.SALES_STAFF, sales, conversation, card, "{\"action\":\"CREATE_QUOTE\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_QUOTE_REQUEST_CLOSED"));
        verify(quotes, never()).draft(any(), any());
        verify(quoteRequests, never()).closeProject(any(), any());
    }

    @Test
    @DisplayName("TC-F13-02 (14 BR-22): a project's quote request card becomes one quote of every design, and the request "
            + "closes; a closed request is not quoted")
    void projectQuoteRequestCard() throws Exception {
        UUID project = project(alice);
        UUID requestId = Identifiers.newId();
        when(quoteRequests.projectRequest(requestId)).thenReturn(Optional.of(projectRequest(requestId, project, alice,
                "OPEN")));
        documentCards.projectQuoteRequested(requestId);
        Map<String, Object> posted = jdbc.queryForMap("SELECT id, conversation_id FROM chat.message WHERE card_kind ="
                + " 'QUOTE_REQUEST' AND conversation_id IN (SELECT id FROM chat.conversation WHERE customer_id = ?)",
                alice.customer());
        UUID conversation = (UUID) posted.get("conversation_id");
        UUID card = (UUID) posted.get("id");
        claim(sales, conversation);

        UUID quote = quoteRow(alice);
        when(quotes.draft(any(), any())).thenReturn(quoteCard(quote, alice, "DRAFT", 1));
        String acted = body(cardAction(Role.SALES_STAFF, sales, conversation, card,
                "{\"action\":\"CREATE_QUOTE\"}").andExpect(status().isOk()));
        JsonNode view = json.readTree(acted).path("data").path("card");
        assertThat(view.path("state").asText()).isEqualTo("ACTED");
        assertThat(view.path("payload").path("quoteId").asText()).isEqualTo(quote.toString());
        assertThat(view.path("payload").path("status").asText()).as("the card says the request is answered")
                .isEqualTo("CLOSED");
        ArgumentCaptor<QuoteCards.Draft> drafted = ArgumentCaptor.forClass(QuoteCards.Draft.class);
        verify(quotes).draft(any(), drafted.capture());
        assertThat(drafted.getValue().lines()).as("one quote line per design of the project").containsExactly(
                new QuoteCards.DraftLine("ACME-CUP-01", 40), new QuoteCards.DraftLine("ACME-CUP-02", 60));
        verify(quoteRequests).closeProject(requestId, sales);

        // Another card of a request already closed (by Sales from the request inbox): nothing is drawn up from it.
        UUID closedId = Identifiers.newId();
        when(quoteRequests.projectRequest(closedId)).thenReturn(Optional.of(projectRequest(closedId, project, alice,
                "OPEN")));
        documentCards.projectQuoteRequested(closedId);
        Map<String, Object> other = jdbc.queryForMap("SELECT id, conversation_id FROM chat.message WHERE card_kind ="
                + " 'QUOTE_REQUEST' AND id <> ? AND conversation_id IN (SELECT id FROM chat.conversation WHERE"
                + " customer_id = ?)", card, alice.customer());
        UUID secondConversation = (UUID) other.get("conversation_id");
        if (!secondConversation.equals(conversation)) {
            claim(sales, secondConversation);
        }
        when(quoteRequests.projectRequest(closedId)).thenReturn(Optional.of(projectRequest(closedId, project, alice,
                "CLOSED")));
        cardAction(Role.SALES_STAFF, sales, secondConversation, (UUID) other.get("id"), "{\"action\":\"CREATE_QUOTE\"}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("CHAT_CARD_ACTION_NOT_ALLOWED"));
        verify(quotes).draft(any(), any());
    }

    @Test
    @DisplayName("16 §4.3: the quote card - the customer accepts on it through the quote module; Sales cannot accept for them")
    void quoteCard() throws Exception {
        UUID conversation = openAsCustomer(alice, "Bao gia coc giay");
        claim(sales, conversation);
        UUID quote = quoteRow(alice);
        when(quotes.quote(quote)).thenReturn(Optional.of(quoteCard(quote, alice, "SENT", 1)));
        documentCards.quoteChanged(new QuoteStatusChanged(quote, "QT-1", alice.customer(), 1, "DRAFT", "SENT", sales,
                Instant.now()));
        documentCards.quoteChanged(new QuoteStatusChanged(quote, "QT-1", alice.customer(), 1, "DRAFT", "SENT", sales,
                Instant.now()));
        UUID card = jdbc.queryForObject("SELECT id FROM chat.message WHERE conversation_id = ? AND card_kind = 'QUOTE'",
                UUID.class, conversation);
        assertThat(jdbc.queryForObject("SELECT sender_id FROM chat.message WHERE id = ?", UUID.class, card))
                .as("Sales' action, drawn by the system into the customer's open conversation").isEqualTo(sales);

        String shown = body(http.asCustomer(alice.account(), get(MINE + "/" + conversation + "/messages")));
        assertThat(shown).contains("\"customerActions\":[\"ACCEPT\",\"REQUEST_CHANGES\"]");

        cardAction(Role.SALES_STAFF, sales, conversation, card, "{\"action\":\"ACCEPT\"}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("CHAT_CARD_ACTION_NOT_ALLOWED"));
        UUID line = quoteCard(quote, alice, "SENT", 1).lines().get(0).id();
        when(quotes.accept(any(CurrentUser.class), eq(quote), eq(3L), any()))
                .thenReturn(quoteCard(quote, alice, "ACCEPTED", 1));
        cardAction(null, alice.account(), conversation, card,
                "{\"action\":\"ACCEPT\",\"version\":3,\"cartons\":{\"" + line + "\":50}}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.card.state").value("ACTED"))
                .andExpect(jsonPath("$.data.card.payload.status").value("ACCEPTED"));
        verify(quotes).accept(any(CurrentUser.class), eq(quote), eq(3L), eq(Map.of(line, 50)));
        assertThat(jdbc.queryForObject("SELECT actor_type || ':' || note FROM chat.conversation_event WHERE"
                + " conversation_id = ? AND type = 'CARD_ACTION'", String.class, conversation))
                .as("BR-01: logged with who acted").isEqualTo("CUSTOMER:ACCEPT");
        // Acted on: the card offers nothing more.
        cardAction(null, alice.account(), conversation, card, "{\"action\":\"REQUEST_CHANGES\",\"note\":\"x\"}")
                .andExpect(status().isConflict());
        // Bob reaches neither the conversation nor the card (TC-F13-01).
        cardAction(null, bob.account(), conversation, card, "{\"action\":\"ACCEPT\"}").andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("SORT-COL-0303: a customer acting on a card moves its conversation to the top of the staff's queue")
    void aCardActionPutsTheConversationFirstInTheQueue() throws Exception {
        UUID quoted = openAsCustomer(alice, "Bao gia coc giay");
        claim(sales, quoted);
        UUID quote = quoteRow(alice);
        when(quotes.quote(quote)).thenReturn(Optional.of(quoteCard(quote, alice, "SENT", 1)));
        documentCards.quoteChanged(new QuoteStatusChanged(quote, "QT-1", alice.customer(), 1, "DRAFT", "SENT", sales,
                Instant.now()));
        UUID card = jdbc.queryForObject("SELECT id FROM chat.message WHERE conversation_id = ? AND card_kind = 'QUOTE'",
                UUID.class, quoted);
        UUID other = openAsCustomer(bob, "Hoi chuyen khac");
        claim(sales, other);
        assertThat(queue()).as("the later change is first").containsSubsequence(other, quoted);

        UUID line = quoteCard(quote, alice, "SENT", 1).lines().get(0).id();
        when(quotes.accept(any(CurrentUser.class), eq(quote), eq(3L), any()))
                .thenReturn(quoteCard(quote, alice, "ACCEPTED", 1));
        cardAction(null, alice.account(), quoted, card,
                "{\"action\":\"ACCEPT\",\"version\":3,\"cartons\":{\"" + line + "\":50}}")
                .andExpect(status().isOk());

        assertThat(queue()).as("accepting the quote moved the conversation, in every tab of it")
                .containsSubsequence(quoted, other);
        assertThat(jdbc.queryForObject("SELECT coalesce(last_modified_at, created_at) > (SELECT coalesce("
                + "last_modified_at, created_at) FROM chat.conversation WHERE id = ?) FROM chat.conversation WHERE id = ?",
                Boolean.class, other, quoted)).isTrue();
    }

    @Test
    @DisplayName("SORT-COL-0303: a card of a CLOSED conversation moving with its document stamps the row without the "
            + "lifecycle trigger refusing it")
    void aCardOfAClosedConversationStillMoves() throws Exception {
        UUID conversation = openAsCustomer(alice, "Bao gia da dong");
        claim(sales, conversation);
        UUID quote = quoteRow(alice);
        when(quotes.quote(quote)).thenReturn(Optional.of(quoteCard(quote, alice, "SENT", 1)));
        documentCards.quoteChanged(new QuoteStatusChanged(quote, "QT-9", alice.customer(), 1, "DRAFT", "SENT", sales,
                Instant.now()));
        UUID card = jdbc.queryForObject("SELECT id FROM chat.message WHERE conversation_id = ? AND card_kind = 'QUOTE'",
                UUID.class, conversation);
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/messages")
                .contentType("application/json").content("{\"text\":\"Da em nhan\"}")).andExpect(status().isCreated());
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/status")
                .contentType("application/json").content("{\"status\":\"RESOLVED\"}")).andExpect(status().isOk());
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE chat.conversation SET reopen_until = NOW() - INTERVAL '1 hour' WHERE id = ?", conversation));
        assertThat(lifecycle.close(conversation)).isTrue();
        String key = "SELECT coalesce(last_modified_at, created_at) FROM chat.conversation WHERE id = ?";
        java.sql.Timestamp before = jdbc.queryForObject(key, java.sql.Timestamp.class, conversation);

        boolean moved = tx.execute(s -> cards.update(card, CardState.SUPERSEDED, null, Actor.system(), null,
                "{\"quoteStatus\":\"EXPIRED\"}"));

        assertThat(moved).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM chat.conversation WHERE id = ?", String.class, conversation))
                .isEqualTo("CLOSED");
        assertThat(jdbc.queryForObject(key, java.sql.Timestamp.class, conversation)).isAfter(before);
    }

    private List<UUID> queue() throws Exception {
        List<UUID> ids = new java.util.ArrayList<>();
        json.readTree(body(perform(Role.SALES_STAFF, sales, get(STAFF + "?mine=true&sort=UPDATED&size=50"))
                .andExpect(status().isOk()))).path("data").path("items")
                .forEach(item -> ids.add(UUID.fromString(item.path("id").asText())));
        return ids;
    }

    @Test
    @DisplayName("BR-10: a print sample card is answered by its customer only; a reprint says why")
    void sampleApprovalCard() throws Exception {
        UUID conversation = openAsCustomer(alice, "Mau in");
        claim(sales, conversation);
        UUID round = Identifiers.newId();
        UUID card = systemCard(conversation, CardKind.SAMPLE_APPROVAL, "{\"roundId\":\"" + round
                + "\",\"status\":\"WAITING\",\"roundNo\":1}");
        cardAction(Role.SALES_STAFF, sales, conversation, card, "{\"action\":\"APPROVE\"}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("CHAT_CARD_ACTION_NOT_ALLOWED"));
        cardAction(null, alice.account(), conversation, card, "{\"action\":\"REQUEST_REPRINT\"}")
                .andExpect(status().isBadRequest());
        when(samples.answer(alice.customer(), alice.account(), round, null, false, "Lech mau logo"))
                .thenReturn(round(round, alice, "REPRINT_REQUESTED"));
        cardAction(null, alice.account(), conversation, card,
                "{\"action\":\"REQUEST_REPRINT\",\"note\":\"Lech mau logo\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.card.state").value("ACTED"))
                .andExpect(jsonPath("$.data.card.payload.status").value("REPRINT_REQUESTED"));
        verify(samples, never()).answer(any(), eq(sales), any(), any(), any(Boolean.class), any());
    }

    @Test
    @DisplayName("BR-06: transfer details only as the system's card - account from configuration, VietQR; never typed")
    void transferDetailsCard() throws Exception {
        UUID conversation = openAsCustomer(alice, "Chuyen khoan");
        claim(sales, conversation);
        UUID installment = Identifiers.newId();
        CustomerInstallments.Transfer transfer = new CustomerInstallments.Transfer(installment, alice.customer(),
                Identifiers.newId(), "HD-20261112-000001-1", Identifiers.newId(), "SO-20261112-000001", 1, "Dot 1",
                new BigDecimal("15000000"), new BigDecimal("15000000"), "VND", LocalDate.now(), "DUE", false,
                "HD-20261112-000001-1 DOT1");
        JsonNode payload = tx.execute(s -> documentCards.transferPayload(transfer, false));
        assertThat(payload.path("bank").path("accountNumber").asText()).isEqualTo("0000000000");
        assertThat(payload.path("transferContent").asText()).isEqualTo("HD-20261112-000001-1 DOT1");
        String qr = payload.path("vietQr").asText();
        assertThat(qr).startsWith("000201010212").contains("A000000727").contains("9700000110000000000")
                .contains("540815000000").contains("HD-20261112-000001-1 DOT1").contains("6304");
        assertThat(qr.substring(qr.length() - 4)).matches("[0-9A-F]{4}");

        // Bob's installment is not Alice's conversation's to send (BR-02).
        UUID bobs = Identifiers.newId();
        when(installments.transfer(bobs)).thenReturn(Optional.of(new CustomerInstallments.Transfer(bobs,
                bob.customer(), Identifiers.newId(), "HD-X", Identifiers.newId(), "SO-X", 1, "Dot 1", BigDecimal.TEN,
                BigDecimal.TEN, "VND", null, "DUE", false, "HD-X DOT1")));
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/cards/transfer-details")
                .contentType(MediaType.APPLICATION_JSON).content("{\"installmentId\":\"" + bobs + "\"}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CHAT_CONTEXT_NOT_FOUND"));
        // Typing the company's account number is refused: the card is the way.
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"Anh chuyen vao STK 0000 000 000 giup em\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("Audit round 2 C2: transfer details sent from the general conversation land in the conversation of "
            + "the contract's project, naming the project - not in whichever conversation Sales had open")
    void transferDetailsGoWhereTheContractsCardsGo() throws Exception {
        UUID general = openAsCustomer(alice, "Chuyen khoan");
        claim(sales, general);
        UUID project = project(alice);
        UUID order = order(alice);
        UUID contract = contractOfProject(alice, project, order);
        UUID installment = Identifiers.newId();
        when(installments.transfer(installment)).thenReturn(Optional.of(new CustomerInstallments.Transfer(installment,
                alice.customer(), contract, "HD-C2-1", order, "SO-C2", 1, "Dot 1", new BigDecimal("1000000"),
                new BigDecimal("1000000"), "VND", LocalDate.now(), "DUE", false, "HD-C2-1 DOT1")));

        JsonNode sent = json.readTree(body(perform(Role.SALES_STAFF, sales,
                post(STAFF + "/" + general + "/cards/transfer-details").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"installmentId\":\"" + installment + "\"}")).andExpect(status().isCreated())))
                .path("data");
        UUID landed = UUID.fromString(sent.path("conversationId").asText());
        assertThat(landed).as("not the general conversation Sales had open").isNotEqualTo(general);
        assertThat(jdbc.queryForObject("SELECT project_id FROM chat.conversation WHERE id = ?", UUID.class, landed))
                .isEqualTo(project);
        assertThat(sent.path("card").path("payload").path("projectId").asText()).isEqualTo(project.toString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.message WHERE conversation_id = ? AND card_kind ="
                + " 'PAYMENT_INFO'", Long.class, general)).isZero();
    }

    /** A contract of {@code order}, placed from a quote of {@code project}: the contract's project is that quote's. */
    private UUID contractOfProject(Portal who, UUID project, UUID order) {
        UUID quote = Identifiers.newId();
        UUID contract = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, revision, valid_until,
                        version, created_at, project_id, sent_at, sent_by, responded_at, responded_by,
                        converted_order_id, converted_at)
                    VALUES (?, ?, ?, ?, 'CONVERTED', 1, NOW() + interval '7 days', 0, NOW(), ?, NOW(), ?, NOW(), ?, ?,
                        NOW())""", quote, "QT-C2-" + quote.toString().substring(24), UUID.randomUUID(), who.customer(),
                    project, sales, who.account(), order);
            jdbc.update("""
                    INSERT INTO ordering.sales_contract (id, contract_number, order_id, status, seller_name,
                        seller_tax_code, seller_address, seller_representative, seller_representative_title, buyer_name,
                        buyer_address, buyer_representative, buyer_representative_title, free_sample_rounds, sent_at,
                        sent_by, sent_document_key, cancelled_at, cancelled_by, cancellation_reason)
                    VALUES (?, ?, ?, 'CANCELLED', 'Seller', '0312345678', 'Addr', 'Rep', 'Director', 'Buyer', 'Addr',
                        'Rep', 'Director', 0, NOW(), ?, 'contracts/k.pdf', NOW(), ?, 'redrawn')""",
                    contract, "HD-C2-" + contract.toString().substring(24), order, sales, sales);
        });
        return contract;
    }

    @Test
    @DisplayName("16 §4.6: an order status card lands in the customer's open conversation, once per event, the newer superseding")
    void orderStatusCard() throws Exception {
        UUID conversation = openAsCustomer(alice, "Hoi giao hang");
        UUID order = order(alice);
        ShipmentStatusChanged handed = shipment(order, alice, "HANDED_OVER");
        documentCards.shipmentChanged(handed);
        documentCards.shipmentChanged(handed);
        documentCards.shipmentChanged(shipment(order, alice, "DELIVERED"));
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT card_state, card_payload->>'status' AS status"
                + " FROM chat.message WHERE conversation_id = ? AND card_kind = 'ORDER_STATUS' ORDER BY seq",
                conversation);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("card_state")).isEqualTo("SUPERSEDED");
        assertThat(rows.get(1).get("status")).isEqualTo("DELIVERED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation WHERE customer_id = ?", Long.class,
                alice.customer())).as("no conversation opened for it").isEqualTo(1L);
    }

    @Test
    @DisplayName("CHAT-HOP-DONG D3 (F2, F3): a card about a new document prefers the customer's general conversation to "
            + "a newer one about another document, and landing there leaves it general")
    void aCardPrefersTheGeneralConversation() throws Exception {
        UUID general = openAsCustomer(alice, "Hoi chung");
        UUID project = project(alice);
        UUID topic = UUID.fromString(json.readTree(http.asCustomer(alice.account(), post(MINE)
                .contentType(MediaType.APPLICATION_JSON).content("{\"contextKind\":\"DESIGN_PROJECT\",\"contextId\":\""
                        + project + "\",\"text\":\"Du an moi\"}")).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data").path("id").asText());
        jdbc.update("UPDATE chat.conversation SET last_message_at = NOW() + INTERVAL '1 minute' WHERE id = ?", topic);
        UUID order = order(alice);
        documentCards.shipmentChanged(shipment(order, alice, "HANDED_OVER"));
        assertThat(jdbc.queryForObject("SELECT conversation_id FROM chat.message WHERE card_kind = 'ORDER_STATUS' AND"
                + " card_payload->>'orderId' = ?", UUID.class, order.toString()))
                .as("the general one, not the newer one about the project").isEqualTo(general);
        assertThat(jdbc.queryForObject("SELECT general FROM chat.conversation WHERE id = ?", Boolean.class, general))
                .isTrue();
        assertThat(conversations.findOpenAbout(alice.customer(), null)).get()
                .extracting(com.stockflow.chat.internal.domain.Conversation::id).isEqualTo(general);
    }

    @Test
    @DisplayName("CSAT: a resolved conversation is rated once, on the survey card; not before it is resolved")
    void csat() throws Exception {
        UUID conversation = openAsCustomer(alice, "Cam on");
        claim(sales, conversation);
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"Da xu ly\"}")).andExpect(status().isCreated());
        http.asCustomer(alice.account(), post(MINE + "/" + conversation + "/csat")
                .contentType(MediaType.APPLICATION_JSON).content("{\"score\":5}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("CHAT_CSAT_NOT_OPEN"));
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/status")
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"RESOLVED\"}")).andExpect(status().isOk());
        UUID survey = jdbc.queryForObject("SELECT id FROM chat.message WHERE conversation_id = ? AND card_kind ="
                + " 'CSAT_SURVEY'", UUID.class, conversation);
        cardAction(null, alice.account(), conversation, survey, "{\"action\":\"RATE\",\"score\":4,\"comment\":\"Nhanh\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.card.state").value("ACTED"));
        http.asCustomer(alice.account(), post(MINE + "/" + conversation + "/csat")
                .contentType(MediaType.APPLICATION_JSON).content("{\"score\":1}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("CHAT_CSAT_ALREADY_GIVEN"));
        assertThat(jdbc.queryForObject("SELECT csat_score FROM chat.conversation WHERE id = ?", Integer.class,
                conversation)).isEqualTo(4);
        assertThat(log(conversation)).contains("CSAT_SUBMITTED");
        perform(Role.SALES_MANAGER, people().staff("SALES_MANAGER"), get("/api/v1/chat/reports/agents")
                .param("from", LocalDate.now().minusDays(1).toString()).param("to", LocalDate.now().plusDays(1).toString())
                .param("agentId", sales.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total.csatAverage").value(4.0))
                .andExpect(jsonPath("$.data.total.answered").value(1));
    }

    @Test
    @DisplayName("Audit B1: the survey is answered only while the conversation is RESOLVED - the customer writing again "
            + "reopens it and closes the card, which then offers no RATE")
    void csatClosesWhenTheConversationReopens() throws Exception {
        UUID conversation = openAsCustomer(alice, "Hoi gia");
        claim(sales, conversation);
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"Da xu ly\"}")).andExpect(status().isCreated());
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/status")
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"RESOLVED\"}")).andExpect(status().isOk());
        UUID survey = jdbc.queryForObject("SELECT id FROM chat.message WHERE conversation_id = ? AND card_kind ="
                + " 'CSAT_SURVEY'", UUID.class, conversation);
        assertThat(cardState(survey)).isEqualTo("OPEN");

        http.asCustomer(alice.account(), post(MINE + "/" + conversation + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"Con mot cau nua\"}"))
                .andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("SELECT status FROM chat.conversation WHERE id = ?", String.class,
                conversation)).isNotEqualTo("RESOLVED");
        assertThat(cardState(survey)).as("nothing to rate any more").isEqualTo("CLOSED");
        cardAction(null, alice.account(), conversation, survey, "{\"action\":\"RATE\",\"score\":4}")
                .andExpect(status().is4xxClientError());
    }

    private String cardState(UUID message) {
        return jdbc.queryForObject("SELECT card_state FROM chat.message WHERE id = ?", String.class, message);
    }

    // ---- helpers

    private StaffFixtures people() {
        return new StaffFixtures(jdbc, tx, entityManager);
    }

    private Portal portal(StaffFixtures people) {
        UUID account = people.staff("CUSTOMER");
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        return new Portal(customer, account);
    }

    private UUID design(Portal who) {
        UUID design = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, created_at,
                    current_artifacts, name, project_id)
                VALUES (?, ?, ?, ?, 'DRAFT', NOW(), '{}'::jsonb, 'Coc logo xanh', ?)""", design, who.customer(),
                DemoData.PRODUCT_CUP, who.account(), ReferenceRows.designProject(jdbc, who.customer())));
        return design;
    }

    private UUID project(Portal who) {
        UUID project = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                VALUES (?, ?, ?, 'Bo nhan dien quan', 'ACTIVE', NOW())""", project, who.customer(), who.account()));
        return project;
    }

    private static QuoteRequests.ProjectRequest projectRequest(UUID id, UUID project, Portal who, String status) {
        return new QuoteRequests.ProjectRequest(id, project, "Bo nhan dien quan", who.customer(),
                LocalDate.now().plusDays(30), Instant.now(), status, List.of(
                new QuoteRequests.ProjectLine(Identifiers.newId(), "Coc logo xanh", "APPROVED", "ACME-CUP-01", 40),
                new QuoteRequests.ProjectLine(Identifiers.newId(), "Coc logo do", "APPROVED", "ACME-CUP-02", 60)));
    }

    /** An open request of one line: {@code design} at 40 cartons, as it is now, with its SKU once approved. */
    private static QuoteRequests.ProjectRequest oneLine(UUID id, UUID project, UUID design, Portal who,
                                                        String designStatus, String sku) {
        return new QuoteRequests.ProjectRequest(id, project, "Bo nhan dien quan", who.customer(),
                LocalDate.now().plusDays(30), Instant.now(), "OPEN", List.of(
                new QuoteRequests.ProjectLine(design, "Coc logo xanh", designStatus, sku, 40)));
    }

    private UUID quoteRow(Portal who) {
        UUID quote = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, revision, valid_until,
                    version, created_at, legacy_no_project)
                VALUES (?, ?, ?, ?, 'DRAFT', 1, NOW() + interval '7 days', 0, NOW(), true)""", quote,
                "QT-CHAT-" + quote.toString().substring(24), UUID.randomUUID(), who.customer()));
        return quote;
    }

    private UUID order(Portal who) {
        UUID order = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount,
                    currency, placed_at, version, created_at, hold_reason)
                VALUES (?, ?, ?, ?, 'ON_HOLD', 1000, 'VND', NOW(), 0, NOW(), 'CREDIT')""", order,
                "SO-20991231-%06d".formatted(ThreadLocalRandom.current().nextInt(1_000_000)), who.customer(),
                UUID.randomUUID()));
        return order;
    }

    private static QuoteCards.Card quoteCard(UUID id, Portal who, String status, int revision) {
        UUID line = UUID.nameUUIDFromBytes(("line" + id).getBytes(StandardCharsets.UTF_8));
        return new QuoteCards.Card(id, "QT-1", who.customer(), status, revision, Instant.now().plusSeconds(86_400),
                null, List.of(new QuoteCards.Line(line, 1, "ACME-CUP-01", 40, 50, 2000, new BigDecimal("1500"),
                new BigDecimal("3000000"), null)), new BigDecimal("3240000"), null, null, null, null, Instant.now(),
                3);
    }

    private static SampleRoundCards.Card round(UUID round, Portal who, String status) {
        return new SampleRoundCards.Card(round, 1, Identifiers.newId(), "PO-1", "SAMPLE_PENDING", Identifiers.newId(),
                who.customer(), status, null, Instant.now(), Instant.now(),
                List.of(new SampleRoundCards.Sku(Identifiers.newId(), "ACME-CUP-01", null, List.of(), null, null)),
                List.of(),
                List.of());
    }

    private static ShipmentStatusChanged shipment(UUID order, Portal who, String status) {
        return new ShipmentStatusChanged(Identifiers.newId(), Identifiers.newId(), "SH-1", order, "SO-1",
                who.customer(), null, null, status, null, 2, "Xe tai", null, null, Instant.now());
    }

    private UUID systemCard(UUID conversation, CardKind kind, String payload) {
        return tx.execute(s -> cards.postInto(writer.lock(conversation), null, kind, cards.readPayload(payload),
                null, Actor.system()).messageId());
    }

    /** The quote's request id the order module derives from the quote request's (QuoteFromRequestService). */
    private static UUID draftId(String scope, UUID request) {
        return UUID.nameUUIDFromBytes(("quote-from-request:" + scope + ":" + request).getBytes(StandardCharsets.UTF_8));
    }

    private UUID openAsCustomer(Portal who, String text) throws Exception {
        String answer = body(http.asCustomer(who.account(), post(MINE).contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"" + text + "\"}")).andExpect(status().isCreated()));
        return UUID.fromString(json.readTree(answer).path("data").path("id").asText());
    }

    private void claim(UUID agent, UUID conversation) throws Exception {
        perform(Role.SALES_STAFF, agent, post(STAFF + "/" + conversation + "/claim")).andExpect(status().isOk());
    }

    private ResultActions cardAction(Role role, UUID user, UUID conversation, UUID card, String body)
            throws Exception {
        MockHttpServletRequestBuilder request = post((role == null ? MINE : STAFF) + "/" + conversation + "/cards/"
                + card + "/actions").contentType(MediaType.APPLICATION_JSON).content(body);
        return role == null ? http.asCustomer(user, request) : perform(role, user, request);
    }

    private ResultActions perform(Role role, UUID user, MockHttpServletRequestBuilder request) throws Exception {
        return http.asRole(role, user, request);
    }

    private String log(UUID conversation) {
        return String.join(",", jdbc.queryForList("SELECT type FROM chat.conversation_event WHERE conversation_id = ?"
                + " ORDER BY occurred_at", String.class, conversation));
    }

    private static String body(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
