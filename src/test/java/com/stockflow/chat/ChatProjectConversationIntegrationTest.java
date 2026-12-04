package com.stockflow.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.chat.internal.service.DocumentCards;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.ShipmentStatusChanged;
import com.stockflow.design.api.QuoteRequests;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * One conversation per design project plus one general conversation (design §7.0, owner decision Q8,
 * V20270301000800), over HTTP with the real security chain and database: where cards land, that the customer opens no
 * second conversation of a scope, the list's order and labels, the staff's move of a message into a project's
 * conversation, and the project dossier on both sides. The design module's requests are stood in for by
 * {@link QuoteRequests}; cards are drawn by calling {@link DocumentCards} as the listeners do.
 */
@SecuredIntegrationTest
class ChatProjectConversationIntegrationTest {

    private static final String MINE = "/api/v1/chat/me/conversations";
    private static final String STAFF = "/api/v1/chat/conversations";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @MockitoBean QuoteRequests quoteRequests;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired DocumentCards documentCards;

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
        when(quoteRequests.lockProjectRequest(any())).thenAnswer(call -> quoteRequests.projectRequest(
                call.getArgument(0)));
    }

    @Test
    @DisplayName("Q8: a project's quote request card lands in that project's conversation, an order of no project's "
            + "card in the general one; the list puts the general one first and names each one's project")
    void cardsLandByProject() throws Exception {
        UUID project = project(alice, "Bo nhan dien quan");
        UUID requestId = Identifiers.newId();
        when(quoteRequests.projectRequest(requestId)).thenReturn(Optional.of(request(requestId, project, alice,
                "Bo nhan dien quan")));
        documentCards.projectQuoteRequested(requestId);
        UUID order = order(alice);
        documentCards.shipmentChanged(new ShipmentStatusChanged(Identifiers.newId(), Identifiers.newId(), "SH-1",
                order, "SO-1", alice.customer(), null, null, "HANDED_OVER", null, 2, "Xe tai", null, null,
                Instant.now()));

        UUID requestConversation = jdbc.queryForObject("SELECT conversation_id FROM chat.message WHERE card_kind ="
                + " 'QUOTE_REQUEST' AND card_payload->>'requestId' = ?", UUID.class, requestId.toString());
        UUID orderConversation = jdbc.queryForObject("SELECT conversation_id FROM chat.message WHERE card_kind ="
                + " 'ORDER_STATUS' AND card_payload->>'orderId' = ?", UUID.class, order.toString());
        assertThat(jdbc.queryForObject("SELECT project_id FROM chat.conversation WHERE id = ?", UUID.class,
                requestConversation)).isEqualTo(project);
        assertThat(jdbc.queryForObject("SELECT project_id IS NULL AND general FROM chat.conversation WHERE id = ?",
                Boolean.class, orderConversation)).as("a legacy document's card goes to the general one").isTrue();
        assertThat(jdbc.queryForObject("SELECT card_payload->>'projectName' FROM chat.message WHERE card_kind ="
                + " 'QUOTE_REQUEST' AND card_payload->>'requestId' = ?", String.class, requestId.toString()))
                .isEqualTo("Bo nhan dien quan");
        // The project's conversation is newer: still the general one comes first.
        jdbc.update("UPDATE chat.conversation SET last_message_at = NOW() + INTERVAL '1 hour' WHERE id = ?",
                requestConversation);

        JsonNode rows = json.readTree(body(http.asCustomer(alice.account(), get(MINE)).andExpect(status().isOk())))
                .path("data").path("items");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).path("id").asText()).isEqualTo(orderConversation.toString());
        assertThat(rows.get(0).path("general").asBoolean()).isTrue();
        assertThat(rows.get(0).path("project").isMissingNode() || rows.get(0).path("project").isNull()).isTrue();
        assertThat(rows.get(1).path("project").path("id").asText()).isEqualTo(project.toString());
        assertThat(rows.get(1).path("project").path("name").asText()).isEqualTo("Bo nhan dien quan");
        assertThat(rows.get(1).path("latestStatus").path("cardKind").asText()).isEqualTo("QUOTE_REQUEST");
        assertThat(rows.get(1).has("unread")).isTrue();

        http.asCustomer(alice.account(), get(MINE).param("projectId", project.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(requestConversation.toString()));
    }

    @Test
    @DisplayName("Q8: the customer opens no second conversation - opening again, fresh or not, reuses the open one "
            + "of the scope; a document of the project opens the project's")
    void noSecondConversation() throws Exception {
        UUID project = project(alice, "Du an A");
        UUID general = open(alice, "{\"text\":\"Xin chao\"}");
        assertThat(open(alice, "{\"text\":\"Lan nua\",\"fresh\":true,\"subject\":\"Chu de khac\"}"))
                .isEqualTo(general);
        UUID projectConversation = open(alice, "{\"contextKind\":\"DESIGN_PROJECT\",\"contextId\":\"" + project
                + "\",\"text\":\"Ve du an\"}");
        assertThat(projectConversation).isNotEqualTo(general);
        assertThat(open(alice, "{\"contextKind\":\"DESIGN_PROJECT\",\"contextId\":\"" + project + "\"}"))
                .isEqualTo(projectConversation);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation WHERE customer_id = ?", Long.class,
                alice.customer())).isEqualTo(2L);
        // Another customer's project is not theirs to open a conversation of (16 BR-02).
        http.asCustomer(bob.account(), post(MINE).contentType(MediaType.APPLICATION_JSON).content(
                "{\"contextKind\":\"DESIGN_PROJECT\",\"contextId\":\"" + project + "\",\"text\":\"x\"}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CHAT_CONTEXT_NOT_FOUND"));
    }

    @Test
    @DisplayName("Q8: two first cards of one project at the same time open one conversation of it, not two")
    void concurrentFirstCards() throws Exception {
        UUID project = project(alice, "Du an song song");
        List<UUID> requests = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            UUID requestId = Identifiers.newId();
            when(quoteRequests.projectRequest(requestId)).thenReturn(Optional.of(request(requestId, project, alice,
                    "Du an song song")));
            requests.add(requestId);
        }
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Object>> done = new ArrayList<>();
            for (UUID requestId : requests) {
                done.add(pool.submit((Callable<Object>) () -> {
                    start.await(10, TimeUnit.SECONDS);
                    documentCards.projectQuoteRequested(requestId);
                    return null;
                }));
            }
            for (Future<Object> each : done) {
                each.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation WHERE customer_id = ? AND project_id = ?",
                Long.class, alice.customer(), project)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT conversation_id) FROM chat.message WHERE card_kind ="
                + " 'QUOTE_REQUEST' AND card_payload->>'projectId' = ?", Long.class, project.toString())).isEqualTo(1L);
    }

    @Test
    @DisplayName("Q8: Sales move a customer's message from the general conversation into a project's - a copy there, "
            + "a line here, MESSAGE_MOVED on both; again is the same move; a system line is not moved")
    void moveMessage() throws Exception {
        UUID project = project(alice, "Du an chuyen");
        UUID general = open(alice, "{\"text\":\"Toi muon in them coc\"}");
        UUID message = jdbc.queryForObject("SELECT id FROM chat.message WHERE conversation_id = ? AND sender_type ="
                + " 'CUSTOMER'", UUID.class, general);
        String move = "{\"projectId\":\"" + project + "\"}";
        // Only whoever steers the conversation moves its messages.
        http.asRole(Role.SALES_STAFF, sales, post(STAFF + "/" + general + "/messages/" + message + "/move")
                .contentType(MediaType.APPLICATION_JSON).content(move))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("CHAT_NOT_ASSIGNEE"));
        http.asRole(Role.SALES_STAFF, sales, post(STAFF + "/" + general + "/claim")).andExpect(status().isOk());

        JsonNode moved = json.readTree(body(http.asRole(Role.SALES_STAFF, sales, post(STAFF + "/" + general
                + "/messages/" + message + "/move").contentType(MediaType.APPLICATION_JSON).content(move))
                .andExpect(status().isOk()))).path("data");
        UUID target = UUID.fromString(moved.path("conversationId").asText());
        assertThat(moved.path("replayed").asBoolean()).isFalse();
        assertThat(jdbc.queryForObject("SELECT project_id FROM chat.conversation WHERE id = ?", UUID.class, target))
                .isEqualTo(project);
        assertThat(jdbc.queryForObject("SELECT body FROM chat.message WHERE conversation_id = ? AND sender_type ="
                + " 'CUSTOMER'", String.class, target)).isEqualTo("Toi muon in them coc");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.message WHERE conversation_id = ? AND sender_type ="
                + " 'SYSTEM' AND body LIKE '%Du an chuyen%'", Long.class, general)).isEqualTo(1L);
        assertThat(log(general)).contains("MESSAGE_MOVED");
        assertThat(log(target)).contains("MESSAGE_MOVED");

        JsonNode again = json.readTree(body(http.asRole(Role.SALES_STAFF, sales, post(STAFF + "/" + general
                + "/messages/" + message + "/move").contentType(MediaType.APPLICATION_JSON).content(move))
                .andExpect(status().isOk()))).path("data");
        assertThat(again.path("replayed").asBoolean()).isTrue();
        assertThat(again.path("conversationId").asText()).isEqualTo(target.toString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.message WHERE conversation_id = ? AND sender_type ="
                + " 'CUSTOMER'", Long.class, target)).as("moved once").isEqualTo(1L);

        UUID systemLine = jdbc.queryForObject("SELECT id FROM chat.message WHERE conversation_id = ? AND sender_type ="
                + " 'SYSTEM' ORDER BY seq DESC LIMIT 1", UUID.class, general);
        http.asRole(Role.SALES_STAFF, sales, post(STAFF + "/" + general + "/messages/" + systemLine + "/move")
                .contentType(MediaType.APPLICATION_JSON).content(move))
                .andExpect(status().is4xxClientError());
        // Bob's project is not Alice's: no move into it.
        UUID bobs = project(bob, "Du an cua Bob");
        http.asRole(Role.SALES_STAFF, sales, post(STAFF + "/" + general + "/messages/" + message + "/move")
                .contentType(MediaType.APPLICATION_JSON).content("{\"projectId\":\"" + bobs + "\"}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CHAT_CONTEXT_NOT_FOUND"));
    }

    @Test
    @DisplayName("§7.4: the project dossier - the customer reads only what they were sent, the staff the drafts too; "
            + "another customer's project is not found")
    void dossier() throws Exception {
        UUID project = project(alice, "Du an ho so");
        UUID draft = quote(alice, project, "DRAFT", false);
        UUID sent = quote(alice, project, "SENT", true);

        JsonNode mine = json.readTree(body(http.asCustomer(alice.account(), get("/api/v1/chat/me/projects/" + project
                + "/dossier")).andExpect(status().isOk()))).path("data");
        assertThat(mine.path("project").path("name").asText()).isEqualTo("Du an ho so");
        assertThat(ids(mine.path("quotes"))).containsExactly(sent.toString());

        JsonNode staff = json.readTree(body(http.asRole(Role.SALES_STAFF, sales, get("/api/v1/chat/projects/"
                + project + "/dossier")).andExpect(status().isOk()))).path("data");
        assertThat(ids(staff.path("quotes"))).containsExactlyInAnyOrder(sent.toString(), draft.toString());

        http.asCustomer(bob.account(), get("/api/v1/chat/me/projects/" + project + "/dossier"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CHAT_CONTEXT_NOT_FOUND"));
    }

    @Test
    @DisplayName("§7.6: the request card follows its merge ask - merged into a quote (outcome MERGED; the quote's number "
            + "only once the customer was sent it), or declined with Sales' reason read from the request")
    void theRequestCardFollowsTheMergeAsk() throws Exception {
        UUID project = project(alice, "Du an gop");
        UUID requestId = Identifiers.newId();
        UUID quote = Identifiers.newId();
        when(quoteRequests.projectRequest(requestId)).thenReturn(Optional.of(merging(requestId, project, "OPEN",
                new QuoteRequests.Merge(quote, "QT-20261203-0001", true, "PENDING", null, null, false, null, null))));
        documentCards.projectQuoteRequested(requestId);
        assertThat(payload(requestId).path("merge").path("state").asText()).isEqualTo("PENDING");
        assertThat(payload(requestId).path("outcome").isNull()).isTrue();

        UUID supplement = Identifiers.newId();
        when(quoteRequests.projectRequest(requestId)).thenReturn(Optional.of(merging(requestId, project, "CLOSED",
                new QuoteRequests.Merge(quote, "QT-20261203-0001", true, "ABSORBED", supplement,
                        "QT-20261203-0001-BS1", false, null, Instant.now()))));
        documentCards.projectQuoteRequestChanged(requestId);
        JsonNode merged = payload(requestId);
        assertThat(merged.path("outcome").asText()).isEqualTo("MERGED");
        assertThat(merged.path("merge").path("quoteNumber").asText()).isEqualTo("QT-20261203-0001");
        assertThat(merged.path("merge").path("intoQuoteNumber").isNull()).as("a supplement never sent is not named")
                .isTrue();
        when(quoteRequests.projectRequest(requestId)).thenReturn(Optional.of(merging(requestId, project, "CLOSED",
                new QuoteRequests.Merge(quote, "QT-20261203-0001", true, "ABSORBED", supplement,
                        "QT-20261203-0001-BS1", true, null, Instant.now()))));
        documentCards.projectQuoteRequestChanged(requestId);
        assertThat(payload(requestId).path("merge").path("intoQuoteNumber").asText())
                .isEqualTo("QT-20261203-0001-BS1");

        UUID declined = Identifiers.newId();
        when(quoteRequests.projectRequest(declined)).thenReturn(Optional.of(merging(declined, project, "OPEN",
                new QuoteRequests.Merge(quote, "QT-20261203-0001", true, "DECLINED", null, null, false,
                        "Mau nay can bao gia rieng", Instant.now()))));
        documentCards.projectQuoteRequested(declined);
        assertThat(payload(declined).path("merge").path("declineReason").asText())
                .isEqualTo("Mau nay can bao gia rieng");
        assertThat(payload(declined).path("outcome").isNull()).isTrue();
    }

    // ---- helpers

    private QuoteRequests.ProjectRequest merging(UUID id, UUID project, String status,
                                                 QuoteRequests.Merge merge) {
        return new QuoteRequests.ProjectRequest(id, project, "Du an gop", alice.customer(),
                LocalDate.now().plusDays(30), Instant.now(), status, List.of(new QuoteRequests.ProjectLine(Identifiers.newId(), "Coc logo xanh",
                "APPROVED", "ACME-CUP-01", 40)), null, null, merge.state(), null, merge);
    }

    private JsonNode payload(UUID requestId) throws Exception {
        return json.readTree(jdbc.queryForObject("SELECT card_payload::text FROM chat.message WHERE card_kind = "
                + "'QUOTE_REQUEST' AND card_payload->>'requestId' = ?", String.class, requestId.toString()));
    }

    private Portal portal(StaffFixtures people) {
        UUID account = people.staff("CUSTOMER");
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        return new Portal(customer, account);
    }

    private UUID project(Portal who, String name) {
        UUID project = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                VALUES (?, ?, ?, ?, 'ACTIVE', NOW())""", project, who.customer(), who.account(), name));
        return project;
    }

    private static QuoteRequests.ProjectRequest request(UUID id, UUID project, Portal who, String name) {
        return new QuoteRequests.ProjectRequest(id, project, name, who.customer(), LocalDate.now().plusDays(30),
                Instant.now(), "OPEN", List.of(new QuoteRequests.ProjectLine(Identifiers.newId(), "Coc logo xanh",
                "PENDING_REVIEW", null, 40)));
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

    private UUID quote(Portal who, UUID project, String status, boolean sent) {
        UUID quote = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, revision, valid_until,
                    version, created_at, project_id, sent_at, sent_by)
                VALUES (?, ?, ?, ?, ?, 1, NOW() + interval '7 days', 0, NOW(), ?, ?, ?)""", quote,
                "QT-DOS-" + quote.toString().substring(24), UUID.randomUUID(), who.customer(), status, project,
                sent ? java.sql.Timestamp.from(Instant.now()) : null, sent ? sales : null));
        return quote;
    }

    private UUID open(Portal who, String request) throws Exception {
        String answer = body(http.asCustomer(who.account(), post(MINE).contentType(MediaType.APPLICATION_JSON)
                .content(request)).andExpect(status().isCreated()));
        return UUID.fromString(json.readTree(answer).path("data").path("id").asText());
    }

    private static List<String> ids(JsonNode quotes) {
        List<String> ids = new ArrayList<>();
        quotes.forEach(q -> ids.add(q.path("quote").path("id").asText()));
        return ids;
    }

    private String log(UUID conversation) {
        return String.join(",", jdbc.queryForList("SELECT type FROM chat.conversation_event WHERE conversation_id = ?"
                + " ORDER BY occurred_at", String.class, conversation));
    }

    private static String body(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
