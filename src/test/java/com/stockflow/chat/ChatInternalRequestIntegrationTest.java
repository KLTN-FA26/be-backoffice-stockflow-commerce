package com.stockflow.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.util.List;
import java.util.UUID;

import static com.stockflow.chat.ChatOverhaulHttp.STAFF;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Internal questions, escalation and who answers (CHAT-HOP-DONG D4, D5, D6) over HTTP, the real role matrix and the
 * real database: "Chờ bộ phận khác" names a colleague who is told, answers on the question's own page without reading
 * the conversation, and brings it back; an escalation names a supervisor who is told; a supervisor answers only what
 * was escalated to them, else takes it over; and the database itself refuses a wait on nobody.
 */
@SecuredIntegrationTest
class ChatInternalRequestIntegrationTest {

    private static final String REQUESTS = "/api/v1/chat/internal-requests";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired com.stockflow.chat.internal.service.ChatLifecycle lifecycle;
    @Autowired com.stockflow.chat.internal.service.InternalRequests requests;
    @Autowired jakarta.persistence.EntityManagerFactory entityManagerFactory;
    @Autowired org.springframework.context.ApplicationContext context;

    private ChatOverhaulHttp chat;
    private com.stockflow.support.SalesOwners owners;
    private ChatOverhaulHttp.Portal alice;
    private UUID sales;
    private UUID otherSales;
    private UUID accountant;
    private UUID warehouse;
    private UUID warehouseStaff;
    private UUID manager;
    private UUID otherManager;

    @BeforeEach
    void setUp() {
        chat = new ChatOverhaulHttp(new SecuredMvc(mvc, decoder), jdbc, tx, entityManager, json);
        owners = new com.stockflow.support.SalesOwners(context);
        alice = chat.portal();
        sales = chat.people.staff("SALES_STAFF");
        otherSales = chat.people.staff("SALES_STAFF");
        accountant = chat.people.staff("ACCOUNTANT");
        warehouse = chat.people.staff("WAREHOUSE_MANAGER");
        warehouseStaff = chat.people.staff("WAREHOUSE_STAFF");
        manager = chat.people.staff("SALES_MANAGER");
        otherManager = chat.people.staff("SALES_MANAGER");
    }

    @Test
    @DisplayName("D4: asked - WAITING_ON_INTERNAL, a staff note and the bell (B5, the customer's code, never the name); "
            + "answered - ACTIVE, the answer a note of the person asked, the asker told (B6)")
    void askAndAnswer() throws Exception {
        UUID conversation = chat.active(alice, sales);
        JsonNode asked = chat.data(chat.ask(Role.SALES_STAFF, sales, conversation, accountant, "Khach con no bao nhieu?",
                null).andExpect(status().isCreated()));
        UUID request = UUID.fromString(asked.path("id").asText());
        assertThat(asked.path("status").asText()).isEqualTo("OPEN");
        assertThat(chat.statusOf(conversation)).isEqualTo("WAITING_ON_INTERNAL");
        assertThat(chat.bells(accountant)).singleElement().asString()
                .contains(alice.code()).doesNotContain(alice.name()).contains("/admin/chat/requests/" + request);
        String notes = ChatOverhaulHttp.body(chat.staff(Role.SALES_STAFF, sales,
                get(STAFF + "/" + conversation + "/messages")));
        assertThat(notes).contains("Khach con no bao nhieu?").contains("INTERNAL_NOTE");

        // The person asked reads the question, never the conversation (16 §2, BR-16).
        chat.staff(Role.ACCOUNTANT, accountant, get(REQUESTS).param("side", "ASSIGNED")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].id").value(request.toString()));
        chat.staff(Role.ACCOUNTANT, accountant, get(REQUESTS + "/" + request)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.canAnswer").value(true))
                .andExpect(jsonPath("$.data.canOpenConversation").value(false))
                .andExpect(jsonPath("$.data.customerCode").value(alice.code()));
        chat.staff(Role.ACCOUNTANT, accountant, get(STAFF + "/" + conversation)).andExpect(status().isForbidden());
        // Nobody else learns the question exists.
        chat.staff(Role.SALES_STAFF, otherSales, get(REQUESTS + "/" + request)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("CHAT_INTERNAL_REQUEST_NOT_FOUND"));
        chat.staff(Role.SALES_STAFF, otherSales, answer(request, "Toi tra loi")).andExpect(status().isNotFound());
        chat.staff(Role.SALES_STAFF, sales, answer(request, "Toi tu tra loi")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_NOT_ASSIGNEE"));

        chat.staff(Role.ACCOUNTANT, accountant, answer(request, "Con 5 trieu")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ANSWERED"));
        assertThat(chat.statusOf(conversation)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.message WHERE conversation_id = ? AND kind ="
                + " 'INTERNAL_NOTE' AND sender_id = ? AND body = 'Con 5 trieu'", Long.class, conversation, accountant))
                .isOne();
        assertThat(chat.bells(sales)).anySatisfy(bell -> assertThat(bell).contains(alice.code())
                .doesNotContain(alice.name()).contains("trả lời câu hỏi nội bộ"));
        chat.staff(Role.ACCOUNTANT, accountant, answer(request, "Lan nua")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_INTERNAL_REQUEST_CLOSED"));
        assertThat(jdbc.queryForList("SELECT type FROM chat.conversation_event WHERE conversation_id = ? ORDER BY"
                + " occurred_at", String.class, conversation))
                .contains("INTERNAL_REQUEST_OPENED", "INTERNAL_REQUEST_ANSWERED");
    }

    @Test
    @DisplayName("D4: two people asked - the first answer keeps the wait; withdrawing the last brings it back (B7); "
            + "resolving withdraws what is open")
    void twoQuestionsWithdrawAndResolve() throws Exception {
        UUID conversation = chat.active(alice, sales);
        UUID first = chat.id(chat.ask(Role.SALES_STAFF, sales, conversation, accountant, "Cong no?", null));
        UUID second = chat.id(chat.ask(Role.SALES_STAFF, sales, conversation, warehouse, "Ton kho?", null));
        chat.ask(Role.SALES_STAFF, sales, conversation, warehouse, "Lan nua?", null)
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));

        chat.staff(Role.ACCOUNTANT, accountant, answer(first, "Het no")).andExpect(status().isOk());
        assertThat(chat.statusOf(conversation)).as("another question is still open").isEqualTo("WAITING_ON_INTERNAL");

        chat.staff(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/internal-requests/" + second
                + "/withdrawal")).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("WITHDRAWN"));
        assertThat(chat.statusOf(conversation)).isEqualTo("ACTIVE");
        assertThat(chat.bells(warehouse)).last().asString().contains("rút").contains(alice.code())
                .doesNotContain(alice.name());

        UUID third = chat.id(chat.ask(Role.SALES_STAFF, sales, conversation, accountant, "Hoa don?", false));
        assertThat(chat.statusOf(conversation)).as("wait=false asks without waiting").isEqualTo("ACTIVE");
        chat.move(Role.SALES_STAFF, sales, conversation, "{\"status\":\"RESOLVED\"}").andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT status || '/' || withdrawn_reason FROM chat.internal_request WHERE"
                + " id = ?", String.class, third)).isEqualTo("WITHDRAWN/CONVERSATION_ENDED");
    }

    @Test
    @DisplayName("D4/D5 over POST .../status: a wait needs a question (inline, through ACTIVE from ASSIGNED); the "
            + "person asked must hold the permission; the customer writing brings it back")
    void statusMovesOfTheWait() throws Exception {
        UUID conversation = chat.openGeneral(alice, "Xin bao gia");
        chat.claim(sales, conversation);
        chat.move(Role.SALES_STAFF, sales, conversation, "{\"status\":\"WAITING_ON_INTERNAL\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_INTERNAL_REQUEST_REQUIRED"));
        chat.move(Role.SALES_STAFF, sales, conversation, "{\"status\":\"WAITING_ON_INTERNAL\",\"internalRequest\":"
                + "{\"assigneeId\":\"" + warehouseStaff + "\",\"question\":\"Ton kho?\"}}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_CONSULTEE_NOT_AVAILABLE"));
        assertThat(chat.statusOf(conversation)).isEqualTo("ASSIGNED");

        chat.move(Role.SALES_STAFF, sales, conversation, "{\"status\":\"WAITING_ON_INTERNAL\",\"internalRequest\":"
                + "{\"assigneeId\":\"" + accountant + "\",\"question\":\"Cong no?\"}}").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("WAITING_ON_INTERNAL"))
                .andExpect(jsonPath("$.data.waitingOn").value("INTERNAL"))
                .andExpect(jsonPath("$.data.waitingFor.userId").value(accountant.toString()))
                .andExpect(jsonPath("$.data.openInternalRequests").value(1));
        assertThat(jdbc.queryForList("SELECT to_status FROM chat.conversation_event WHERE conversation_id = ? AND"
                + " type = 'STATUS_CHANGED' ORDER BY occurred_at", String.class, conversation))
                .as("through ACTIVE, two stored moves").containsSubsequence("ACTIVE", "WAITING_ON_INTERNAL");

        chat.send(alice, conversation, "Sao lau vay?").andExpect(status().isCreated());
        assertThat(chat.statusOf(conversation)).as("D5: the customer wrote again").isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.internal_request WHERE conversation_id = ? AND"
                + " status = 'OPEN'", Long.class, conversation)).as("the question stays open").isOne();
    }

    @Test
    @DisplayName("D6: an escalation names an active supervisor, who is told (B3, WARN); the agent is told when it comes "
            + "back (B4); another supervisor takes it over before answering")
    void escalationAndWhoAnswers() throws Exception {
        UUID conversation = chat.active(alice, sales);
        chat.move(Role.SALES_STAFF, sales, conversation, "{\"status\":\"ESCALATED\",\"reason\":\"Giam gia\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_ESCALATION_TARGET_INVALID"));
        chat.move(Role.SALES_STAFF, sales, conversation, "{\"status\":\"ESCALATED\",\"reason\":\"Giam gia\","
                + "\"targetUserId\":\"" + otherSales + "\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_ESCALATION_TARGET_INVALID"));
        chat.staff(Role.SALES_STAFF, sales, get("/api/v1/chat/supervisors")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.userId == '" + manager + "')]").exists());

        chat.move(Role.SALES_STAFF, sales, conversation, "{\"status\":\"ESCALATED\",\"reason\":\"Giam gia\","
                + "\"targetUserId\":\"" + manager + "\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.escalatedToId").value(manager.toString()))
                .andExpect(jsonPath("$.data.waitingOn").value("SUPERVISOR"));
        assertThat(jdbc.queryForObject("SELECT severity FROM notification.user_notification WHERE recipient_id = ?"
                + " AND dedupe_key LIKE 'chat-escalated:%'", String.class, manager)).isEqualTo("WARN");
        assertThat(chat.bells(manager)).last().asString().contains(alice.code()).doesNotContain(alice.name());

        // 16 BR-12 (O5): the supervisor it went to answers; another takes it over first.
        chat.reply(Role.SALES_MANAGER, otherManager, conversation, "Toi tra loi").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_NOT_ASSIGNEE"));
        chat.staff(Role.SALES_MANAGER, otherManager, get(STAFF + "/" + conversation)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.canReply").value(false))
                .andExpect(jsonPath("$.data.canTakeOver").value(true));
        chat.reply(Role.SALES_MANAGER, manager, conversation, "Quan ly tra loi").andExpect(status().isCreated());
        // F34: the agent still answers while it is escalated.
        chat.reply(Role.SALES_STAFF, sales, conversation, "Em van tra loi").andExpect(status().isCreated());

        chat.move(Role.SALES_MANAGER, manager, conversation, "{\"status\":\"ACTIVE\"}").andExpect(status().isOk());
        assertThat(chat.bells(sales)).anySatisfy(bell -> assertThat(bell).contains("Quản lý đã xử lý")
                .contains(alice.code()));

        chat.staff(Role.SALES_MANAGER, otherManager, post(STAFF + "/" + conversation + "/assignment")
                .contentType(MediaType.APPLICATION_JSON).content("{\"agentId\":\"" + otherManager + "\"}"))
                .andExpect(status().isOk());
        chat.reply(Role.SALES_MANAGER, otherManager, conversation, "Da tiep quan").andExpect(status().isCreated());
        assertThat(chat.bells(otherManager)).as("taking over is no bell to oneself")
                .noneMatch(bell -> bell.contains("giao cho bạn"));
    }

    @Test
    @DisplayName("D4 stated again: the database refuses, at commit, a conversation waiting on nobody")
    void theDatabaseRefusesAWaitOnNobody() throws Exception {
        UUID conversation = chat.active(alice, sales);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update("UPDATE chat.conversation SET status ="
                + " 'WAITING_ON_INTERNAL' WHERE id = ?", conversation)))
                .hasStackTraceContaining("no open internal question");
        assertThat(chat.statusOf(conversation)).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("review MAJOR 5: a conversation auto-closed with a question open withdraws it (CONVERSATION_ENDED), "
            + "under the same lock, and tells the person asked")
    void anAutoCloseWithdrawsTheOpenQuestions() throws Exception {
        UUID conversation = chat.active(alice, sales);
        UUID request = chat.id(chat.ask(Role.SALES_STAFF, sales, conversation, accountant, "Cong no?", false));
        chat.move(Role.SALES_STAFF, sales, conversation, "{\"status\":\"WAITING_ON_CUSTOMER\"}")
                .andExpect(status().isOk());
        tx.executeWithoutResult(s -> jdbc.update("UPDATE chat.conversation SET status_changed_at = NOW() - INTERVAL"
                + " '30 days' WHERE id = ?", conversation));
        assertThat(lifecycle.autoClose(conversation)).isTrue();
        assertThat(chat.statusOf(conversation)).isEqualTo("AUTO_CLOSED");
        assertThat(jdbc.queryForObject("SELECT status || '/' || withdrawn_reason FROM chat.internal_request WHERE"
                + " id = ?", String.class, request)).isEqualTo("WITHDRAWN/CONVERSATION_ENDED");
        assertThat(chat.bells(accountant)).last().asString().contains("rút").contains("kết thúc");
    }

    @Test
    @DisplayName("review MINOR e: the asker who no longer reads the conversation no longer reads its question or "
            + "answer; the person asked still does")
    void theAskerWhoLostTheConversation() throws Exception {
        UUID conversation = chat.active(alice, sales);
        UUID request = chat.id(chat.ask(Role.SALES_STAFF, sales, conversation, accountant, "Cong no?", null));
        chat.staff(Role.ACCOUNTANT, accountant, answer(request, "Con 5 trieu")).andExpect(status().isOk());
        chat.staff(Role.SALES_STAFF, sales, get(REQUESTS + "/" + request)).andExpect(status().isOk());
        // The customer moves to another salesperson; their open conversations follow (BR-S06, after the commit).
        owners.own(alice.customer(), otherSales);
        com.stockflow.support.Await.until("the conversation follows the new owner", java.time.Duration.ofSeconds(20),
                () -> otherSales.equals(jdbc.queryForObject("SELECT assigned_agent_id FROM chat.conversation WHERE"
                        + " id = ?", UUID.class, conversation)));

        chat.staff(Role.SALES_STAFF, sales, get(REQUESTS + "/" + request)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("CHAT_INTERNAL_REQUEST_NOT_FOUND"));
        chat.staff(Role.SALES_STAFF, sales, get(REQUESTS).param("side", "ASKED")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].id").value(request.toString()))
                .andExpect(jsonPath("$.data.items[0].question").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].answer").doesNotExist());
        chat.staff(Role.ACCOUNTANT, accountant, get(REQUESTS + "/" + request)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.answer").value("Con 5 trieu"));
    }

    @Test
    @DisplayName("side=ALL: the questions asked of me and by me in one list, the one changed last first in every side")
    void bothSidesInOneListChangedLastFirst() throws Exception {
        UUID byMe = chat.id(chat.ask(Role.SALES_STAFF, sales, chat.active(alice, sales), accountant, "Cong no?", false));
        UUID ofMe = chat.id(chat.ask(Role.SALES_STAFF, otherSales, chat.active(chat.portal(), otherSales), sales,
                "Giup toi?", false));
        UUID byMeToo = chat.id(chat.ask(Role.SALES_STAFF, sales, chat.active(chat.portal(), sales), accountant,
                "Hoa don?", false));
        // The order of asking is byMe, ofMe, byMeToo; the order of the last change is the other way about, whatever
        // asked_at says (SORT-COL-0303).
        stamp(byMeToo, 1);
        stamp(ofMe, 2);
        stamp(byMe, 3);

        assertThat(sidesIds(sales, "ALL")).containsExactly(byMe, ofMe, byMeToo);
        assertThat(sidesIds(sales, "ASKED")).containsExactly(byMe, byMeToo);
        assertThat(sidesIds(sales, "ASSIGNED")).containsExactly(ofMe);
        assertThat(sidesIds(sales, null)).as("without a side: asked of me").containsExactly(ofMe);
        assertThat(sidesIds(accountant, "ALL")).as("the accountant asked nobody").containsExactly(byMe, byMeToo);
        // A change is what moves a question up: answering the oldest one puts it first.
        chat.staff(Role.ACCOUNTANT, accountant, answer(byMeToo, "Da gui")).andExpect(status().isOk());
        assertThat(sidesIds(sales, "ALL")).first().isEqualTo(byMeToo);
    }

    private List<UUID> sidesIds(UUID user, String side) throws Exception {
        Role role = user.equals(accountant) ? Role.ACCOUNTANT : Role.SALES_STAFF;
        var request = get(REQUESTS).param("size", "50");
        if (side != null) {
            request = request.param("side", side);
        }
        List<UUID> ids = new java.util.ArrayList<>();
        chat.data(chat.staff(role, user, request).andExpect(status().isOk())).path("items")
                .forEach(item -> ids.add(UUID.fromString(item.path("id").asText())));
        return ids;
    }

    /** The question last changed {@code days} days into 2001: later means higher in a list, and any real change is later still. */
    private void stamp(UUID request, int days) {
        tx.executeWithoutResult(s -> jdbc.update("UPDATE chat.internal_request SET last_modified_at = "
                + "TIMESTAMPTZ '2001-01-01 00:00:00+00' + make_interval(days => ?) WHERE id = ?", days, request));
    }

    @Test
    @DisplayName("review MAJOR 3: a page of questions is a fixed number of statements, however many rows")
    void aPageOfQuestionsIsAFixedNumberOfStatements() throws Exception {
        UUID first = chat.active(alice, sales);
        chat.ask(Role.SALES_STAFF, sales, first, accountant, "Mot?", false).andExpect(status().isCreated());
        long one = statementsOf(() -> requests.mine(com.stockflow.support.SalesOwners.caller(accountant,
                Role.ACCOUNTANT), com.stockflow.chat.internal.domain.InternalRequestSide.ASSIGNED, null, 0, 20));
        for (int i = 0; i < 3; i++) {
            ChatOverhaulHttp.Portal other = chat.portal();
            UUID conversation = chat.active(other, sales);
            chat.ask(Role.SALES_STAFF, sales, conversation, accountant, "Them " + i, false)
                    .andExpect(status().isCreated());
        }
        long four = statementsOf(() -> requests.mine(com.stockflow.support.SalesOwners.caller(accountant,
                Role.ACCOUNTANT), com.stockflow.chat.internal.domain.InternalRequestSide.ASSIGNED, null, 0, 20));
        assertThat(four).as("statements for 4 rows, as for 1").isEqualTo(one);
    }

    private long statementsOf(Runnable call) {
        org.hibernate.stat.Statistics statistics = entityManagerFactory.unwrap(org.hibernate.SessionFactory.class)
                .getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        try {
            call.run();
            return statistics.getPrepareStatementCount();
        } finally {
            statistics.setStatisticsEnabled(false);
        }
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder answer(UUID request,
                                                                                                      String text) {
        return post(REQUESTS + "/" + request + "/answer").contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"" + text + "\"}");
    }
}
