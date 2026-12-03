package com.stockflow.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.chat.api.ChatCardKind;
import com.stockflow.chat.api.ChatContextKind;
import com.stockflow.chat.api.ChatContextRef;
import com.stockflow.chat.api.ChatService;
import com.stockflow.chat.api.PostCardCommand;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.chat.internal.service.ChatLifecycle;
import com.stockflow.common.security.Role;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static com.stockflow.chat.ChatOverhaulHttp.MINE;
import static com.stockflow.chat.ChatOverhaulHttp.STAFF;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Merging (D7), snoozing (D8), Sales reopening (D9), a second general conversation (D2), "awaiting reply" (D12.1) and
 * the documents to attach (D12.6) over HTTP, the real role matrix and the real database.
 */
@SecuredIntegrationTest
class ChatMergeIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired ChatService chatApi;
    @Autowired ChatLifecycle lifecycle;
    @Autowired ConversationRepository conversations;
    @Autowired Clock clock;

    private ChatOverhaulHttp chat;
    private ChatOverhaulHttp.Portal alice;
    private ChatOverhaulHttp.Portal bob;
    private UUID sales;
    private UUID otherSales;
    private UUID accountant;
    private UUID manager;

    @BeforeEach
    void setUp() {
        chat = new ChatOverhaulHttp(new SecuredMvc(mvc, decoder), jdbc, tx, entityManager, json);
        alice = chat.portal();
        bob = chat.portal();
        sales = chat.people.staff("SALES_STAFF");
        otherSales = chat.people.staff("SALES_STAFF");
        accountant = chat.people.staff("ACCOUNTANT");
        manager = chat.people.staff("SALES_MANAGER");
    }

    @Test
    @DisplayName("D7: merged - open cards re-posted (the old copy says where), contexts copied, questions moved, markers "
            + "advanced, the source CLOSED into the target, the target takes the wait; audited, logged on both")
    void mergeMovesWhatIsLive() throws Exception {
        UUID order = chat.order(alice.customer());
        UUID source = chat.id(chat.open(alice, "{\"contextKind\":\"ORDER\",\"contextId\":\"" + order
                + "\",\"text\":\"Don cua toi\"}"));
        chat.claim(sales, source);
        UUID target = chat.openFresh(alice, "Hoi ve don hang");
        chat.claim(sales, target);
        chat.reply(sales, target, "Chao anh").andExpect(status().isCreated());
        chat.move(Role.SALES_STAFF, sales, target, "{\"status\":\"WAITING_ON_CUSTOMER\"}").andExpect(status().isOk());
        UUID card = chatApi.postCard(new PostCardCommand(alice.customer(), new ChatContextRef(ChatContextKind.ORDER,
                order), ChatCardKind.ORDER_STATUS, "{\"status\":\"SHIPPED\"}", "Don da giao", null)).messageId();
        assertThat(conversationOf(card)).isEqualTo(source);
        UUID request = chat.id(chat.ask(Role.SALES_STAFF, sales, source, accountant, "Cong no?", false));
        chat.send(alice, source, "Khi nao giao?").andExpect(status().isCreated());
        Instant waitingSince = instant("SELECT awaiting_reply_since FROM chat.conversation WHERE id = ?", source);

        chat.staff(Role.SALES_STAFF, sales, get(STAFF + "/" + source + "/merge-candidates")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(target.toString()));
        JsonNode merged = chat.data(chat.staff(Role.SALES_STAFF, sales, merge(source, target))
                .andExpect(status().isOk()));
        assertThat(merged.path("id").asText()).isEqualTo(target.toString());
        assertThat(merged.path("mergedFrom").get(0).path("id").asText()).isEqualTo(source.toString());

        assertThat(jdbc.queryForObject("SELECT status || '/' || merged_into_id || '/' || merged_by FROM"
                + " chat.conversation WHERE id = ?", String.class, source))
                .isEqualTo("CLOSED/" + target + "/" + sales);
        assertThat(chat.statusOf(target)).as("the source's customer waits for an answer").isEqualTo("ACTIVE");
        assertThat(instant("SELECT awaiting_reply_since FROM chat.conversation WHERE id = ?", target))
                .isEqualTo(waitingSince);
        assertThat(jdbc.queryForObject("SELECT card_state || '/' || (card_payload ->> 'movedTo') FROM chat.message"
                + " WHERE id = ?", String.class, card)).startsWith("SUPERSEDED/");
        UUID moved = UUID.fromString(jdbc.queryForObject("SELECT card_payload ->> 'movedTo' FROM chat.message WHERE"
                + " id = ?", String.class, card));
        assertThat(jdbc.queryForObject("SELECT conversation_id || '/' || card_state FROM chat.message WHERE id = ?",
                String.class, moved)).isEqualTo(target + "/OPEN");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation_context WHERE conversation_id = ? AND"
                + " order_id = ?", Long.class, target, order)).isOne();
        assertThat(jdbc.queryForObject("SELECT conversation_id FROM chat.internal_request WHERE id = ?", UUID.class,
                request)).isEqualTo(target);
        assertThat(jdbc.queryForObject("SELECT last_read_seq FROM chat.participant_read WHERE conversation_id = ? AND"
                + " user_id = ?", Long.class, source, sales)).isEqualTo(jdbc.queryForObject("SELECT last_message_seq"
                + " FROM chat.conversation WHERE id = ?", Long.class, source));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation_event WHERE type = 'MERGED' AND"
                + " conversation_id IN (?, ?)", Long.class, source, target)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.message WHERE conversation_id IN (?, ?) AND kind ="
                + " 'SYSTEM' AND visibility = 'CUSTOMER' AND body LIKE '%gộp%'", Long.class, source, target))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform.audit_log WHERE resource_type ="
                + " 'chat-conversation' AND resource_id = ?", Long.class, source.toString())).isPositive();

        // After: the customer cannot write in the source, and reopening it leads to the target.
        chat.send(alice, source, "Con do khong?").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_CONVERSATION_ENDED"));
        chat.customer(alice, post(MINE + "/" + source + "/reopen")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(target.toString()));
        chat.customer(alice, get(MINE + "/" + source + "/messages")).andExpect(status().isOk());
        assertThat(conversations.openedBetween(clock.instant().minus(Duration.ofDays(1)),
                clock.instant().plus(Duration.ofDays(1)), sales, 1000))
                .as("a merged duplicate is no conversation never answered").noneMatch(f -> f.id().equals(source))
                .anyMatch(f -> f.id().equals(target));
        chat.staff(Role.SALES_STAFF, sales, merge(source, target)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_MERGE_NOT_ALLOWED"));
    }

    @Test
    @DisplayName("review MAJOR 1: both conversations ask the same person - the merge withdraws the source's question "
            + "(MERGED) and tells them; the target's stays")
    void mergeWithTheSamePersonAskedTwice() throws Exception {
        UUID source = chat.active(alice, sales);
        UUID target = chat.openFresh(alice, "Hoi them");
        UUID asked = chat.id(chat.ask(Role.SALES_STAFF, sales, source, accountant, "Cong no?", false));
        UUID kept = chat.id(chat.ask(Role.SALES_STAFF, sales, target, accountant, "Hoa don?", false));

        chat.staff(Role.SALES_STAFF, sales, merge(source, target)).andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT status || '/' || withdrawn_reason || '/' || conversation_id FROM"
                + " chat.internal_request WHERE id = ?", String.class, asked))
                .isEqualTo("WITHDRAWN/MERGED/" + source);
        assertThat(jdbc.queryForObject("SELECT status || '/' || conversation_id FROM chat.internal_request WHERE"
                + " id = ?", String.class, kept)).isEqualTo("OPEN/" + target);
        assertThat(chat.bells(accountant)).last().asString().contains("rút").contains("gộp")
                .doesNotContain(alice.name());
    }

    @Test
    @DisplayName("D7: only the same agent or a supervisor merges, only the same customer's; another reader of the "
            + "target reads the merged source")
    void whoMergesWhat() throws Exception {
        UUID mine = chat.active(alice, sales);
        UUID theirs = chat.openFresh(alice, "Hoi them");
        chat.staff(Role.SALES_MANAGER, manager, post(STAFF + "/" + theirs + "/assignment")
                .contentType(MediaType.APPLICATION_JSON).content("{\"agentId\":\"" + otherSales + "\"}"))
                .andExpect(status().isOk());
        UUID bobs = chat.openGeneral(bob, "Xin chao");
        chat.claim(otherSales, bobs);

        chat.staff(Role.SALES_STAFF, sales, merge(mine, theirs)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_MERGE_NOT_ALLOWED"));
        // Bob's is not sales' to read: 404, no oracle.
        chat.staff(Role.SALES_STAFF, sales, merge(mine, bobs)).andExpect(status().isNotFound());
        chat.staff(Role.SALES_MANAGER, manager, merge(mine, bobs)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_MERGE_NOT_ALLOWED"));
        chat.staff(Role.ACCOUNTANT, accountant, merge(mine, theirs)).andExpect(status().isForbidden());

        chat.staff(Role.SALES_MANAGER, manager, merge(mine, theirs)).andExpect(status().isOk());
        assertThat(chat.statusOf(mine)).isEqualTo("CLOSED");
        assertThat(chat.bells(sales)).as("B10: the source's agent hears where it went")
                .anySatisfy(bell -> assertThat(bell).contains("gộp").contains(alice.code())
                        .doesNotContain(alice.name()));
        // The target's agent reads the source.
        chat.staff(Role.SALES_STAFF, otherSales, get(STAFF + "/" + mine)).andExpect(status().isOk());
    }

    @Test
    @DisplayName("D7 lock order: two merges of the same pair, opposite ways, at once - both conversations locked in "
            + "ascending id, so one merges and the other is refused, never a deadlock")
    void crossedMergesDoNotDeadlock() throws Exception {
        UUID first = chat.active(alice, sales);
        UUID second = chat.openFresh(alice, "Hoi them");
        // The token is stubbed here, once: stubbing the shared JwtDecoder mock from two threads is not safe.
        String token = new SecuredMvc(mvc, decoder).token(Role.SALES_STAFF, sales);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Future<Integer> one = pool.submit(() -> {
                start.await();
                return mvc.perform(merge(first, second).header("Authorization", token)).andReturn().getResponse()
                        .getStatus();
            });
            java.util.concurrent.Future<Integer> other = pool.submit(() -> {
                start.await();
                return mvc.perform(merge(second, first).header("Authorization", token)).andReturn().getResponse()
                        .getStatus();
            });
            start.countDown();
            assertThat(java.util.List.of(one.get(60, java.util.concurrent.TimeUnit.SECONDS),
                    other.get(60, java.util.concurrent.TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation WHERE id IN (?, ?) AND merged_into_id"
                + " IS NOT NULL", Long.class, first, second)).isOne();
    }

    @Test
    @DisplayName("D8: the agent snoozes their own conversation - hidden from their list, woken by the customer and by "
            + "the time (B9); nobody else snoozes it")
    void snooze() throws Exception {
        UUID conversation = chat.active(alice, sales);
        String until = clock.instant().plus(Duration.ofHours(1)).toString();
        chat.staff(Role.SALES_STAFF, otherSales, post(STAFF + "/" + conversation + "/snooze")
                .contentType(MediaType.APPLICATION_JSON).content("{\"until\":\"" + until + "\"}"))
                .andExpect(status().isNotFound());
        chat.staff(Role.SALES_MANAGER, manager, snooze(conversation, until)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_SNOOZE_NOT_ALLOWED"));
        chat.staff(Role.SALES_STAFF, sales, snooze(conversation, clock.instant().plusSeconds(60).toString()))
                .andExpect(status().isBadRequest());
        chat.staff(Role.SALES_STAFF, sales, snooze(conversation, until)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.snoozedByMe").value(true));
        assertThat(listIds(sales, "")).doesNotContain(conversation.toString());
        assertThat(listIds(sales, "&snoozed=ONLY")).contains(conversation.toString());

        chat.send(alice, conversation, "Anh oi").andExpect(status().isCreated());
        assertThat(snoozedUntil(conversation)).as("the customer wrote").isNull();

        chat.staff(Role.SALES_STAFF, sales, snooze(conversation, until)).andExpect(status().isOk());
        chat.staff(Role.SALES_STAFF, sales, delete(STAFF + "/" + conversation + "/snooze")).andExpect(status().isOk());
        assertThat(snoozedUntil(conversation)).isNull();

        chat.staff(Role.SALES_STAFF, sales, snooze(conversation, until)).andExpect(status().isOk());
        tx.executeWithoutResult(s -> jdbc.update("UPDATE chat.conversation SET snoozed_until = NOW() - INTERVAL"
                + " '1 minute' WHERE id = ?", conversation));
        assertThat(lifecycle.wakeSnoozed(conversation)).isTrue();
        assertThat(snoozedUntil(conversation)).isNull();
        assertThat(chat.bells(sales)).anySatisfy(bell -> assertThat(bell).contains("Đến giờ nhắc")
                .contains(alice.code()).doesNotContain(alice.name()));
        assertThat(lifecycle.wakeSnoozed(conversation)).as("woken once").isFalse();
    }

    @Test
    @DisplayName("D9: Sales reopen inside the window (ACTIVE, 200), continue past it (201, a new conversation)")
    void salesReopen() throws Exception {
        UUID conversation = chat.active(alice, sales);
        // Open: nothing to reopen.
        chat.staff(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/reopen"))
                .andExpect(status().isConflict());
        chat.move(Role.SALES_STAFF, sales, conversation, "{\"status\":\"RESOLVED\"}").andExpect(status().isOk());
        chat.staff(Role.SALES_STAFF, otherSales, post(STAFF + "/" + conversation + "/reopen"))
                .andExpect(status().isNotFound());
        chat.staff(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/reopen")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(conversation.toString()))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.message WHERE conversation_id = ? AND card_kind ="
                + " 'CSAT_SURVEY' AND card_state = 'OPEN'", Long.class, conversation)).as("the survey closed").isZero();

        chat.move(Role.SALES_STAFF, sales, conversation, "{\"status\":\"RESOLVED\"}").andExpect(status().isOk());
        tx.executeWithoutResult(s -> jdbc.update("UPDATE chat.conversation SET reopen_until = NOW() - INTERVAL"
                + " '1 minute' WHERE id = ?", conversation));
        JsonNode next = chat.data(chat.staff(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/reopen"))
                .andExpect(status().isCreated()));
        assertThat(next.path("continuedFromId").asText()).isEqualTo(conversation.toString());
        assertThat(next.path("assignedAgentId").asText()).isEqualTo(sales.toString());
    }

    @Test
    @DisplayName("D2/D3: a fresh conversation is a new general one with a subject, up to the cap; without fresh the "
            + "general one is reused even after a document was attached to it (F2)")
    void secondGeneralConversation() throws Exception {
        UUID general = chat.openGeneral(alice, "Xin chao");
        chat.claim(sales, general);
        UUID order = chat.order(alice.customer());
        chat.staff(Role.SALES_STAFF, sales, post(STAFF + "/" + general + "/contexts")
                .contentType(MediaType.APPLICATION_JSON).content("{\"kind\":\"ORDER\",\"id\":\"" + order + "\"}"))
                .andExpect(status().isOk());
        chat.open(alice, "{\"text\":\"Lai la toi\"}").andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.id").value(general.toString()))
                .andExpect(jsonPath("$.data.reused").value(true))
                .andExpect(jsonPath("$.data.general").value(true));

        chat.open(alice, "{\"fresh\":true,\"subject\":\"ab\"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        UUID second = chat.openFresh(alice, "Thiet ke moi");
        UUID third = chat.openFresh(alice, "Bao gia moi");
        assertThat(second).isNotEqualTo(general).isNotEqualTo(third);
        chat.open(alice, "{\"fresh\":true,\"subject\":\"Con nua\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_TOO_MANY_OPEN_CONVERSATIONS"))
                .andExpect(jsonPath("$.details.openConversationIds.length()").value(3));
    }

    @Test
    @DisplayName("D2 under concurrency: two fresh opens at once with one place left under the cap - the per-customer "
            + "chat-open lock lets exactly one through")
    void theCapHoldsUnderConcurrency() throws Exception {
        chat.openGeneral(alice, "Xin chao");
        chat.openFresh(alice, "Thiet ke moi");
        String token = new SecuredMvc(mvc, decoder).token(Role.CUSTOMER, alice.account());
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Callable<Integer> open = () -> {
                start.await();
                return mvc.perform(post(MINE).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"fresh\":true,\"subject\":\"Cung luc\"}"))
                        .andReturn().getResponse().getStatus();
            };
            java.util.concurrent.Future<Integer> one = pool.submit(open);
            java.util.concurrent.Future<Integer> other = pool.submit(open);
            start.countDown();
            assertThat(java.util.List.of(one.get(60, java.util.concurrent.TimeUnit.SECONDS),
                    other.get(60, java.util.concurrent.TimeUnit.SECONDS))).containsExactlyInAnyOrder(201, 409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation WHERE customer_id = ? AND general AND"
                + " status NOT IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED')", Long.class, alice.customer())).isEqualTo(3L);
    }

    @Test
    @DisplayName("D12.1 (F9): awaiting reply is unanswered, not unread - reading leaves it, answering clears it; "
            + "longest wait first")
    void awaitingReplyIsUnanswered() throws Exception {
        UUID conversation = chat.active(alice, sales);
        chat.send(alice, conversation, "Anh oi").andExpect(status().isCreated());
        chat.staff(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/read")).andExpect(status().isOk());
        assertThat(listIds(sales, "&awaitingReply=true")).as("read, not answered").contains(conversation.toString());
        chat.staff(Role.SALES_STAFF, sales, get(STAFF + "/" + conversation)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.waitingOn").value("SALES"))
                .andExpect(jsonPath("$.data.awaitingReplySince").isNotEmpty());
        chat.staff(Role.SALES_STAFF, sales, get(STAFF).param("sort", "WAITING_LONGEST").param("mine", "true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].id").value(conversation.toString()));
        chat.staff(Role.SALES_STAFF, sales, get("/api/v1/chat/inbox/counts")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mineWaitingOnSales").value(1));
        chat.reply(sales, conversation, "Da co").andExpect(status().isCreated());
        assertThat(listIds(sales, "&awaitingReply=true")).doesNotContain(conversation.toString());
    }

    @Test
    @DisplayName("D12.6 (F17): every document kind to attach, the customer's own; an unknown customer 404")
    void documentsToAttach() throws Exception {
        UUID order = chat.order(alice.customer());
        String all = ChatOverhaulHttp.body(chat.staff(Role.SALES_STAFF, sales,
                get("/api/v1/chat/customers/" + alice.customer() + "/documents")).andExpect(status().isOk()));
        assertThat(all).contains(order.toString());
        chat.staff(Role.SALES_STAFF, sales, get("/api/v1/chat/customers/" + alice.customer() + "/documents")
                .param("kind", "EINVOICE")).andExpect(status().isOk());
        chat.staff(Role.SALES_STAFF, sales, get("/api/v1/chat/customers/" + alice.customer() + "/documents")
                .param("kind", "ORDER").param("q", "SO-2099")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].kind").value("ORDER"));
        chat.staff(Role.SALES_STAFF, sales, get("/api/v1/chat/customers/" + UUID.randomUUID() + "/documents"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CUSTOMER_NOT_FOUND"));
        // Review MAJOR 4: once Alice is sales' customer, another salesperson is told she does not exist, on the
        // documents and on the panel beside the conversation alike; the supervisor still sees both.
        chat.active(alice, sales);
        chat.staff(Role.SALES_STAFF, otherSales, get("/api/v1/chat/customers/" + alice.customer() + "/documents"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CUSTOMER_NOT_FOUND"));
        chat.staff(Role.SALES_STAFF, otherSales, get("/api/v1/chat/customers/" + alice.customer() + "/overview"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CUSTOMER_NOT_FOUND"));
        chat.staff(Role.SALES_STAFF, sales, get("/api/v1/chat/customers/" + alice.customer() + "/overview"))
                .andExpect(status().isOk());
        chat.staff(Role.SALES_MANAGER, manager, get("/api/v1/chat/customers/" + alice.customer() + "/documents"))
                .andExpect(status().isOk());
        // The staff's picker, never a customer's.
        chat.customer(alice, get("/api/v1/chat/customers/" + alice.customer() + "/documents"))
                .andExpect(status().isForbidden());
    }

    private java.util.List<String> listIds(UUID agent, String query) throws Exception {
        JsonNode items = chat.data(chat.staff(Role.SALES_STAFF, agent, get(STAFF + "?mine=true" + query))
                .andExpect(status().isOk())).path("items");
        java.util.List<String> ids = new java.util.ArrayList<>();
        items.forEach(item -> ids.add(item.path("id").asText()));
        return ids;
    }

    private Instant snoozedUntil(UUID conversation) {
        return instant("SELECT snoozed_until FROM chat.conversation WHERE id = ?", conversation);
    }

    private Instant instant(String sql, UUID id) {
        java.sql.Timestamp at = jdbc.queryForObject(sql, java.sql.Timestamp.class, id);
        return at == null ? null : at.toInstant();
    }

    private UUID conversationOf(UUID message) {
        return jdbc.queryForObject("SELECT conversation_id FROM chat.message WHERE id = ?", UUID.class, message);
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder merge(UUID source,
                                                                                                     UUID target) {
        return post(STAFF + "/" + source + "/merge").contentType(MediaType.APPLICATION_JSON)
                .content("{\"targetId\":\"" + target + "\"}");
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder snooze(UUID conversation,
                                                                                                      String until) {
        return post(STAFF + "/" + conversation + "/snooze").contentType(MediaType.APPLICATION_JSON)
                .content("{\"until\":\"" + until + "\"}");
    }
}
