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
    @DisplayName("Audit round 2 C1: a merge stays inside one project - the general conversation and a project's are "
            + "never merged (no candidate, 409 mergeOtherProject); nothing moves, both stay open, the view offers no "
            + "merge")
    void noMergeAcrossProjects() throws Exception {
        UUID order = chat.order(alice.customer());
        UUID source = chat.id(chat.open(alice, "{\"contextKind\":\"ORDER\",\"contextId\":\"" + order
                + "\",\"text\":\"Don cua toi\"}"));
        chat.claim(sales, source);
        UUID target = chat.openFresh(alice, "Hoi ve don hang");
        chat.claim(sales, target);
        UUID card = chatApi.postCard(new PostCardCommand(alice.customer(), new ChatContextRef(ChatContextKind.ORDER,
                order), ChatCardKind.ORDER_STATUS, "{\"status\":\"SHIPPED\"}", "Don da giao", null)).messageId();
        UUID asked = chat.id(chat.ask(Role.SALES_STAFF, sales, source, accountant, "Cong no?", false));

        chat.staff(Role.SALES_STAFF, sales, get(STAFF + "/" + source + "/merge-candidates")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
        chat.staff(Role.SALES_STAFF, sales, get(STAFF + "/" + source)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.canMerge").value(false));
        chat.staff(Role.SALES_STAFF, sales, merge(source, target)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_MERGE_NOT_ALLOWED"));
        chat.staff(Role.SALES_MANAGER, manager, merge(target, source)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_MERGE_NOT_ALLOWED"));

        assertThat(chat.statusOf(source)).isNotEqualTo("CLOSED");
        assertThat(chat.statusOf(target)).isNotEqualTo("CLOSED");
        assertThat(jdbc.queryForObject("SELECT conversation_id || '/' || card_state FROM chat.message WHERE id = ?",
                String.class, card)).isEqualTo(source + "/OPEN");
        assertThat(jdbc.queryForObject("SELECT conversation_id FROM chat.internal_request WHERE id = ?", UUID.class,
                asked)).isEqualTo(source);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation WHERE id IN (?, ?) AND merged_into_id"
                + " IS NOT NULL", Long.class, source, target)).isZero();
    }

    @Test
    @DisplayName("D7: who may merge is asked after whose conversations they are - another customer's is 404 to whoever "
            + "may not read it, refused to whoever may; the accountant has no merge at all")
    void whoMergesWhat() throws Exception {
        UUID mine = chat.active(alice, sales);
        UUID theirs = chat.openFresh(alice, "Hoi them");
        UUID bobs = chat.openGeneral(bob, "Xin chao");
        chat.claim(otherSales, bobs);

        chat.staff(Role.SALES_STAFF, sales, merge(mine, theirs)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_MERGE_NOT_ALLOWED"));
        // Bob's is not sales' to read: 404, no oracle.
        chat.staff(Role.SALES_STAFF, sales, merge(mine, bobs)).andExpect(status().isNotFound());
        chat.staff(Role.SALES_MANAGER, manager, merge(mine, bobs)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_MERGE_NOT_ALLOWED"));
        chat.staff(Role.ACCOUNTANT, accountant, merge(mine, theirs)).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("C1 at the database: tg_conversation_merge_project refuses a merge into another project's "
            + "conversation however it is written")
    void theDatabaseRefusesAMergeAcrossProjects() throws Exception {
        UUID general = chat.active(alice, sales);
        UUID project = chat.openFresh(alice, "Hoi them");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE chat.conversation SET merged_into_id = ?, merged_at = NOW(), merged_by = ?, status = 'CLOSED',"
                        + " closed_at = NOW(), status_changed_at = NOW() WHERE id = ?", project, sales, general)))
                .hasMessageContaining("same project");
    }

    @Test
    @DisplayName("Audit round 2 C5: Sales opening the customer's conversation with a first message reuse the open one - "
            + "taking it when it is queued and posting the message; one someone else answers comes back with the "
            + "message not posted (messageNotSent NOT_ASSIGNEE), never a 409 that loses the open")
    void staffOpenOfAReusedConversation() throws Exception {
        UUID queued = chat.openGeneral(alice, "Xin chao");
        assertThat(chat.statusOf(queued)).isEqualTo("QUEUED");
        JsonNode taken = chat.data(chat.staff(Role.SALES_STAFF, sales, post(STAFF)
                .contentType(MediaType.APPLICATION_JSON).content("{\"customerId\":\"" + alice.customer()
                        + "\",\"text\":\"Em chao anh\"}")).andExpect(status().isCreated()));
        assertThat(taken.path("id").asText()).isEqualTo(queued.toString());
        assertThat(taken.path("reused").asBoolean()).isTrue();
        assertThat(taken.path("assignedAgentId").asText()).isEqualTo(sales.toString());
        assertThat(taken.path("messageNotSent").isMissingNode() || taken.path("messageNotSent").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.message WHERE conversation_id = ? AND sender_id = ?"
                + " AND kind = 'TEXT'", Long.class, queued, sales)).isOne();

        JsonNode notPosted = chat.data(chat.staff(Role.SALES_MANAGER, manager, post(STAFF)
                .contentType(MediaType.APPLICATION_JSON).content("{\"customerId\":\"" + alice.customer()
                        + "\",\"text\":\"Anh quan ly day\"}")).andExpect(status().isCreated()));
        assertThat(notPosted.path("id").asText()).isEqualTo(queued.toString());
        assertThat(notPosted.path("messageNotSent").asText()).isEqualTo("NOT_ASSIGNEE");
        assertThat(notPosted.path("assignedAgentId").asText()).as("not taken from its agent").isEqualTo(sales.toString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.message WHERE conversation_id = ? AND sender_id = ?",
                Long.class, queued, manager)).isZero();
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
    @DisplayName("Q8 (replacing D2/D3's fresh general conversations): the customer has one open general conversation - "
            + "opening again, fresh or not, reuses it even after a document was attached to it (F2); another open one "
            + "is a project's")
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
        chat.open(alice, "{\"fresh\":true,\"subject\":\"Chu de moi\"}").andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.id").value(general.toString()));

        UUID project = chat.openFresh(alice, "Thiet ke moi");
        assertThat(project).isNotEqualTo(general);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation WHERE customer_id = ? AND status NOT IN"
                + " ('RESOLVED', 'AUTO_CLOSED', 'CLOSED')", Long.class, alice.customer())).isEqualTo(2L);
    }

    @Test
    @DisplayName("Q8 under concurrency: two fresh opens at once - the per-customer chat-open lock and "
            + "uk_conversation_open_general leave one open general conversation, both answered with it")
    void theCapHoldsUnderConcurrency() throws Exception {
        String token = new SecuredMvc(mvc, decoder).token(Role.CUSTOMER, alice.account());
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Callable<String> open = () -> {
                start.await();
                return chat.data(mvc.perform(post(MINE).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fresh\":true,\"subject\":\"Cung luc\",\"text\":\"Chao\"}"))
                        .andExpect(status().isCreated())).path("id").asText();
            };
            java.util.concurrent.Future<String> one = pool.submit(open);
            java.util.concurrent.Future<String> other = pool.submit(open);
            start.countDown();
            assertThat(one.get(60, java.util.concurrent.TimeUnit.SECONDS))
                    .isEqualTo(other.get(60, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation WHERE customer_id = ? AND general AND"
                + " status NOT IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED')", Long.class, alice.customer())).isEqualTo(1L);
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
