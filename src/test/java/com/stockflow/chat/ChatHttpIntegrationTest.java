package com.stockflow.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The sales chat over HTTP with the real security chain, the real role matrix and the real database (kltn-docs 16,
 * feature F-13): a customer opens a conversation about their own order and writes; Sales take it, answer and write
 * internal notes; the customer never sees a note (16 BR-07); nobody reaches another customer's conversation or names
 * another customer's document (BR-02); a retried send is one message; the moves of 16 §5 and the log of BR-01; and a
 * resolved conversation reopens within its window and continues as a new one after it. Only token decoding is
 * stubbed.
 */
@SecuredIntegrationTest
class ChatHttpIntegrationTest {

    private static final String MINE = "/api/v1/chat/me/conversations";
    private static final String STAFF = "/api/v1/chat/conversations";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired ApplicationContext context;
    @Autowired Clock clock;

    private SecuredMvc http;
    private Portal alice;
    private Portal bob;
    private UUID sales;
    private UUID otherSales;
    private UUID manager;

    /** A customer and its portal account. */
    private record Portal(UUID customer, UUID account) {
    }

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures people = new StaffFixtures(jdbc, tx, entityManager);
        alice = portal(people);
        bob = portal(people);
        sales = people.staff("SALES_STAFF");
        otherSales = people.staff("SALES_STAFF");
        manager = people.staff("SALES_MANAGER");
    }

    @Test
    @DisplayName("16 BR-07: an internal note reaches the staff and never the customer, in any customer response")
    void internalNotesNeverReachTheCustomer() throws Exception {
        UUID conversation = openAsCustomer(alice, null, "Cho toi hoi gia coc giay");
        claim(sales, conversation);
        String note = "Khach nay hay tra cham - ghi chu noi bo";
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/notes")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"" + note + "\",\"mentions\":[\"" + manager + "\"]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.kind").value("INTERNAL_NOTE"))
                .andExpect(jsonPath("$.data.visibility").value("STAFF"));
        reply(sales, conversation, "Chao anh, em gui bao gia ngay a", null).andExpect(status().isCreated());

        String customerMessages = body(http.asCustomer(alice.account(),
                get(MINE + "/" + conversation + "/messages")));
        String customerSince = body(http.asCustomer(alice.account(),
                get(MINE + "/" + conversation + "/messages").param("since", "0")));
        String customerDetail = body(http.asCustomer(alice.account(), get(MINE + "/" + conversation)));
        String customerList = body(http.asCustomer(alice.account(), get(MINE)));
        for (String answer : List.of(customerMessages, customerSince, customerDetail, customerList)) {
            assertThat(answer).doesNotContain(note).doesNotContain("INTERNAL_NOTE").doesNotContain(manager.toString());
        }
        assertThat(customerMessages).contains("Chao anh, em gui bao gia ngay a").contains("Cho toi hoi gia coc giay");

        String staffMessages = body(perform(Role.SALES_STAFF, sales, get(STAFF + "/" + conversation + "/messages")));
        assertThat(staffMessages).contains(note).contains("INTERNAL_NOTE");
        // The note's place in the sequence is the staff's: the customer's catch-up sees the two others only.
        JsonNode since = json.readTree(customerSince).path("data").path("items");
        assertThat(since).hasSize(2);
        assertThat(since.get(0).path("seq").asLong()).isLessThan(since.get(1).path("seq").asLong());
    }

    @Test
    @DisplayName("16 BR-02: another customer's conversation, document and files are out of reach; the staff side refuses a customer")
    void aCustomerReachesOnlyTheirOwn() throws Exception {
        UUID bobsOrder = order(bob.customer());
        UUID alicesOrder = order(alice.customer());
        UUID bobsConversation = openAsCustomer(bob, bobsOrder, "Don cua toi");

        http.asCustomer(alice.account(), get(MINE + "/" + bobsConversation))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CHAT_CONVERSATION_NOT_FOUND"));
        http.asCustomer(alice.account(), get(MINE + "/" + bobsConversation + "/messages"))
                .andExpect(status().isNotFound());
        http.asCustomer(alice.account(), post(MINE + "/" + bobsConversation + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"chen ngang\"}"))
                .andExpect(status().isNotFound());
        http.asCustomer(alice.account(), multipart(MINE + "/" + bobsConversation + "/attachments")
                .file(new MockMultipartFile("file", "a.png", "image/png", new byte[] {1, 2, 3})))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CHAT_CONVERSATION_NOT_FOUND"));
        http.asCustomer(alice.account(), post(MINE + "/" + bobsConversation + "/reopen"))
                .andExpect(status().isNotFound());
        // Naming Bob's order as the context of her own conversation: the same 404 as an order that does not exist.
        http.asCustomer(alice.account(), post(MINE).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contextKind\":\"ORDER\",\"contextId\":\"" + bobsOrder + "\"}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CHAT_CONTEXT_NOT_FOUND"));
        http.asCustomer(alice.account(), get(MINE).param("contextKind", "ORDER").param("contextId",
                bobsOrder.toString())).andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(0));
        // The staff side: a portal account is refused, though it holds chat-conversations.
        http.asCustomer(alice.account(), get(STAFF)).andExpect(status().isForbidden());
        http.asCustomer(alice.account(), get(STAFF + "/" + bobsConversation + "/messages"))
                .andExpect(status().isForbidden());
        http.asCustomer(alice.account(), get("/api/v1/chat/customers/" + bob.customer() + "/overview"))
                .andExpect(status().isForbidden());
        // Sales do not attach Bob's order to Alice's conversation either.
        UUID alicesConversation = openAsCustomer(alice, alicesOrder, "Don cua toi");
        claim(sales, alicesConversation);
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + alicesConversation + "/contexts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"kind\":\"ORDER\",\"id\":\"" + bobsOrder + "\"}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CHAT_CONTEXT_NOT_FOUND"));

        // Her own order: the conversation is about it, reused when she opens again from the same page, and listed
        // on the order's page.
        UUID again = openAsCustomer(alice, alicesOrder, null);
        assertThat(again).isEqualTo(alicesConversation);
        http.asCustomer(alice.account(), get(MINE).param("contextKind", "ORDER").param("contextId",
                        alicesOrder.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(alicesConversation.toString()));
        assertThat(jdbc.queryForObject("SELECT order_id FROM chat.conversation WHERE id = ?", UUID.class,
                alicesConversation)).as("the legacy order column: the order it was opened about").isEqualTo(alicesOrder);
        // The customer panel beside it shows her order, through the order module's api.
        perform(Role.SALES_STAFF, sales, get("/api/v1/chat/customers/" + alice.customer() + "/overview"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.orders[0].id").value(alicesOrder.toString()))
                .andExpect(jsonPath("$.data.conversations[0].id").value(alicesConversation.toString()));
    }

    @Test
    @DisplayName("16, 13 BR-19 (Q12): from a variant's page a customer talks about that variant, only while it is on the storefront")
    void aCustomerTalksAboutAVariantOnTheStorefront() throws Exception {
        UUID variant = jdbc.queryForObject("SELECT id FROM product.variants WHERE sku = 'LY-GIAY-DEMO-12OZ'", UUID.class);
        String body = "{\"contextKind\":\"VARIANT\",\"contextId\":\"" + variant + "\"}";
        String opened = body(http.asCustomer(alice.account(), post(MINE).contentType(MediaType.APPLICATION_JSON)
                .content(body)).andExpect(status().is2xxSuccessful()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation_context WHERE variant_id = ? "
                + "AND kind = 'VARIANT'", Long.class, variant)).isPositive();
        // Staff see which variant it is, by SKU, and can open its page: /products/{productId}/variants/{refId}.
        UUID product = jdbc.queryForObject("SELECT product_id FROM product.variants WHERE id = ?", UUID.class, variant);
        String conversation = json.readTree(opened).path("data").path("id").asText();
        perform(Role.SALES_MANAGER, manager, get(STAFF + "/" + conversation))
                .andExpect(jsonPath("$.data.contexts[0].kind").value("VARIANT"))
                .andExpect(jsonPath("$.data.contexts[0].refId").value(variant.toString()))
                .andExpect(jsonPath("$.data.contexts[0].productId").value(product.toString()))
                .andExpect(jsonPath("$.data.contexts[0].sku").value("LY-GIAY-DEMO-12OZ"));
        // The customer sees it named once and can open its storefront page: /catalog/variants/{slug}.
        String slug = jdbc.queryForObject("SELECT slug FROM product.variants WHERE id = ?", String.class, variant);
        http.asCustomer(alice.account(), get(MINE + "/" + json.readTree(opened).path("data").path("id").asText()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.contexts[0].slug").value(slug));

        // Taken off the storefront: no new conversation about it.
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE product.variants SET status = 'UNPUBLISHED', unpublished_cause = 'OWN', published_at = NULL,"
                        + " published_by = NULL WHERE id = ?", variant));
        try {
            http.asCustomer(bob.account(), post(MINE).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.errorCode").value("CHAT_CONTEXT_NOT_FOUND"));
        } finally {
            tx.executeWithoutResult(s -> jdbc.update(
                    "UPDATE product.variants SET status = 'PUBLISHED', unpublished_cause = NULL, published_at = NOW(),"
                            + " published_by = 'qa' WHERE id = ?", variant));
        }
    }

    @Test
    @DisplayName("a retried send with the same client id is one message; the same id for something else is refused")
    void aRetriedSendIsOneMessage() throws Exception {
        UUID conversation = openAsCustomer(alice, null, null);
        String clientId = "web-" + UUID.randomUUID();
        String first = body(send(alice, conversation, "Gui lai mau", clientId).andExpect(status().isCreated()));
        String retry = body(send(alice, conversation, "Gui lai mau", clientId).andExpect(status().isCreated()));
        assertThat(json.readTree(retry).path("data").path("id").asText())
                .isEqualTo(json.readTree(first).path("data").path("id").asText());
        send(alice, conversation, "Noi dung khac", clientId)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_CLIENT_MESSAGE_ID_REUSED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.message WHERE conversation_id = ?", Long.class,
                conversation)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT last_read_seq FROM chat.participant_read WHERE conversation_id = ?"
                + " AND user_id = ?", Long.class, conversation, alice.account()))
                .as("the sender has read their own message").isEqualTo(1L);
    }

    @Test
    @DisplayName("16 §5 over HTTP: claim, answer, the moves, who may make them, and the log of BR-01")
    void theLifecycleOverHttp() throws Exception {
        UUID conversation = openAsCustomer(alice, null, "Can tu van");
        assertThat(statusOf(conversation)).isEqualTo("QUEUED");
        claim(sales, conversation);
        assertThat(statusOf(conversation)).isEqualTo("ASSIGNED");
        // The claim made Sales the customer's owner: another salesperson no longer reads it, and every write of
        // theirs is answered as for a conversation that does not exist (role screens §C-C, A2).
        perform(Role.SALES_STAFF, otherSales, post(STAFF + "/" + conversation + "/claim"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("CHAT_CONVERSATION_NOT_FOUND"));
        reply(otherSales, conversation, "Em tra loi thay", null)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("CHAT_CONVERSATION_NOT_FOUND"));
        reply(sales, conversation, "Chao anh", null).andExpect(status().isCreated());
        assertThat(statusOf(conversation)).isEqualTo("ACTIVE");
        move(sales, conversation, "CLOSED", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_TRANSITION_NOT_ALLOWED"));
        move(sales, conversation, "REOPENED", null).andExpect(status().isConflict());
        // CHAT-HOP-DONG D4: the wait names the colleague asked; without a question it is refused.
        move(sales, conversation, "WAITING_ON_INTERNAL", "Hoi ke toan").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_INTERNAL_REQUEST_REQUIRED"));
        UUID accountant = new StaffFixtures(jdbc, tx, entityManager).staff("ACCOUNTANT");
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/status")
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"WAITING_ON_INTERNAL\",\"internalRequest\""
                        + ":{\"assigneeId\":\"" + accountant + "\",\"question\":\"Hoi ke toan\"}}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("WAITING_ON_INTERNAL"));
        move(sales, conversation, "RESOLVED", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_TRANSITION_NOT_ALLOWED"));
        move(sales, conversation, "ACTIVE", null).andExpect(status().isOk());
        // D6: an escalation names the supervisor it goes to.
        move(sales, conversation, "ESCALATED", "Giam gia vuot han muc").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_ESCALATION_TARGET_INVALID"));
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/status")
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"ESCALATED\",\"reason\":"
                        + "\"Giam gia vuot han muc\",\"targetUserId\":\"" + manager + "\"}"))
                .andExpect(status().isOk());
        move(sales, conversation, "ACTIVE", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_NOT_ASSIGNEE"));
        perform(Role.SALES_MANAGER, manager, post(STAFF + "/" + conversation + "/status")
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"ACTIVE\"}"))
                .andExpect(status().isOk());
        // Transfer: the agent in charge hands it to a colleague, who then answers.
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/assignment")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"agentId\":\"" + otherSales + "\",\"note\":\"Em nghi phep\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.assignedAgentId").value(otherSales.toString()));
        perform(Role.SALES_STAFF, otherSales, post(STAFF + "/" + conversation + "/assignment")
                .contentType(MediaType.APPLICATION_JSON).content("{\"agentId\":\"" + alice.account() + "\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("CHAT_AGENT_NOT_AVAILABLE"));
        move(otherSales, conversation, "RESOLVED", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RESOLVED"));

        String log = body(perform(Role.SALES_STAFF, sales, get(STAFF + "/" + conversation + "/events")));
        assertThat(log).contains("OPENED", "QUEUED", "CLAIMED", "FIRST_RESPONSE", "TRANSFERRED", "STATUS_CHANGED",
                "Giam gia vuot han muc", sales.toString(), otherSales.toString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation_event WHERE conversation_id = ?"
                + " AND type = 'STATUS_CHANGED'", Long.class, conversation))
                .as("NEW>QUEUED>ASSIGNED>ACTIVE>WAITING_ON_INTERNAL>ACTIVE>ESCALATED>ACTIVE>RESOLVED").isEqualTo(8L);
    }

    @Test
    @DisplayName("16 §5: a resolved conversation reopens within its window; after it the customer continues in a new one")
    void reopenWithinTheWindowContinueAfterIt() throws Exception {
        UUID conversation = openAsCustomer(alice, null, "Hoi hoa don");
        claim(sales, conversation);
        reply(sales, conversation, "Da gui", null).andExpect(status().isCreated());
        move(sales, conversation, "RESOLVED", null).andExpect(status().isOk());

        // Within the window: her word reopens it, and Sales take it up again.
        send(alice, conversation, "Toi chua nhan duoc", null).andExpect(status().isCreated());
        assertThat(statusOf(conversation)).isEqualTo("REOPENED");
        reply(sales, conversation, "Em gui lai a", null).andExpect(status().isCreated());
        assertThat(statusOf(conversation)).isEqualTo("ACTIVE");
        move(sales, conversation, "RESOLVED", null).andExpect(status().isOk());
        http.asCustomer(alice.account(), post(MINE + "/" + conversation + "/reopen")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(conversation.toString()))
                .andExpect(jsonPath("$.data.status").value("REOPENED"));
        move(sales, conversation, "ACTIVE", null).andExpect(status().isOk());
        move(sales, conversation, "RESOLVED", null).andExpect(status().isOk());

        // After the window: writing is refused, and reopening starts a new conversation that continues it.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE chat.conversation SET reopen_until = NOW() - INTERVAL '1"
                + " minute' WHERE id = ?", conversation));
        send(alice, conversation, "Con do khong?", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_CONVERSATION_ENDED"));
        String sequel = body(http.asCustomer(alice.account(), post(MINE + "/" + conversation + "/reopen"))
                .andExpect(status().isOk()));
        JsonNode next = json.readTree(sequel).path("data");
        assertThat(next.path("id").asText()).isNotEqualTo(conversation.toString());
        assertThat(next.path("continuedFromId").asText()).isEqualTo(conversation.toString());
        assertThat(next.path("status").asText()).isIn("QUEUED", "ASSIGNED");
        assertThat(statusOf(conversation)).as("the old one is left as it was").isEqualTo("RESOLVED");
        send(alice, UUID.fromString(next.path("id").asText()), "Con do khong?", null)
                .andExpect(status().isCreated());
    }

    @Test
    @DisplayName("BE-11: the mention picker lists active staff of any role by name, accents ignored; never a customer, "
            + "never a disabled account; C-5: for a conversation, only its readers - a note mentioning anyone else is "
            + "refused, naming them")
    void theMentionPickerOffersActiveStaffOfAnyRole() throws Exception {
        StaffFixtures people = new StaffFixtures(jdbc, tx, entityManager);
        String tag = "Zq" + Long.toString(ThreadLocalRandom.current().nextLong(1L << 40), 36);
        UUID accountant = people.staff("ACCOUNTANT");
        UUID warehouse = people.staff("WAREHOUSE_MANAGER");
        UUID disabled = people.staff("ACCOUNTANT");
        people.setStatus(disabled, "DISABLED");
        name(accountant, "Nguyễn Thị Kế " + tag);
        name(warehouse, "Trần Văn Kho " + tag);
        name(disabled, "Lê Đã Nghỉ " + tag);
        name(alice.account(), "Phạm Khách " + tag);

        JsonNode found = json.readTree(body(perform(Role.SALES_STAFF, sales, get("/api/v1/chat/staff")
                .param("q", "NGUYEN THI KE " + tag.toUpperCase(java.util.Locale.ROOT)))
                .andExpect(status().isOk()))).path("data");
        assertThat(found).hasSize(1);
        assertThat(found.get(0).path("id").asText()).isEqualTo(accountant.toString());
        assertThat(found.get(0).path("name").asText()).isEqualTo("Nguyễn Thị Kế " + tag);
        assertThat(found.get(0).path("role").asText()).isEqualTo("ACCOUNTANT");
        assertThat(found.get(0).path("roleName").asText()).isNotBlank();

        JsonNode tagged = json.readTree(body(perform(Role.SALES_STAFF, sales, get("/api/v1/chat/staff")
                .param("q", tag)).andExpect(status().isOk()))).path("data");
        assertThat(tagged.findValuesAsText("id")).containsExactly(accountant.toString(), warehouse.toString());
        assertThat(tagged.get(1).path("role").asText()).isEqualTo("WAREHOUSE_MANAGER");
        perform(Role.SALES_STAFF, sales, get("/api/v1/chat/staff").param("q", tag).param("limit", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1));
        perform(Role.SALES_STAFF, sales, get("/api/v1/chat/staff").param("q", "%"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(0));
        assertThat(json.readTree(body(perform(Role.SALES_STAFF, sales, get("/api/v1/chat/staff"))
                .andExpect(status().isOk()))).path("data").size()).as("20 when the picker does not say")
                .isBetween(5, 20);
        assertThat(json.readTree(body(perform(Role.SALES_STAFF, sales, get("/api/v1/chat/staff")
                .param("limit", "500")).andExpect(status().isOk()))).path("data").size()).isLessThanOrEqualTo(50);
        http.asCustomer(alice.account(), get("/api/v1/chat/staff")).andExpect(status().isForbidden());

        UUID conversation = openAsCustomer(alice, null, "Hoi cong no");
        claim(sales, conversation);
        // The accountant and the warehouse manager hold no chat permission (QUYET-DINH A6): they read no
        // conversation, so the picker of this one leaves them out and a note may not name them (A4).
        perform(Role.SALES_STAFF, sales, get("/api/v1/chat/staff").param("q", tag)
                .param("conversationId", conversation.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(0));
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/notes")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"Chi ke toan xem giup\",\"mentions\":[\"" + accountant + "\",\"" + warehouse
                        + "\"]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_MENTION_NOT_READER"))
                .andExpect(jsonPath("$.details.userIds.length()").value(2));
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/notes")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"Anh quan ly xem giup\",\"mentions\":[\"" + manager + "\"]}"))
                .andExpect(status().isCreated());
    }

    @Test
    @DisplayName("BE-19: a colleague who reads the conversation but is not the assignee is offered no move and no "
            + "reply; the assignee is; C-C: once the customer is someone else's, another salesperson reads nothing")
    void theViewOffersOnlyWhatTheViewerMayDo() throws Exception {
        UUID conversation = openAsCustomer(alice, null, "Cho hoi");
        perform(Role.SALES_STAFF, otherSales, get(STAFF + "/" + conversation)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.canClaim").value(true))
                .andExpect(jsonPath("$.data.canReply").value(false))
                .andExpect(jsonPath("$.data.nextStatuses.length()").value(0));
        claim(sales, conversation);
        reply(sales, conversation, "Chao anh", null).andExpect(status().isCreated());
        // The claim made sales her owner (16 BR-13): another salesperson no longer reads her conversations.
        perform(Role.SALES_STAFF, otherSales, get(STAFF + "/" + conversation)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("CHAT_CONVERSATION_NOT_FOUND"));
        // The owner's cover in force reads it, and is offered nothing of the assignee's.
        new SalesOwners(context).cover(sales, otherSales, BusinessCalendar.date(clock.instant()));
        perform(Role.SALES_STAFF, otherSales, get(STAFF + "/" + conversation)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.canClaim").value(false))
                .andExpect(jsonPath("$.data.canReply").value(false))
                .andExpect(jsonPath("$.data.canAssign").value(false))
                .andExpect(jsonPath("$.data.nextStatuses.length()").value(0));
        reply(otherSales, conversation, "Chen ngang", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_NOT_ASSIGNEE"));
        perform(Role.SALES_STAFF, sales, get(STAFF + "/" + conversation)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.canReply").value(true))
                .andExpect(jsonPath("$.data.canAssign").value(true))
                .andExpect(jsonPath("$.data.nextStatuses.length()").value(4));
        http.asCustomer(alice.account(), get(MINE + "/" + conversation)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.canReply").doesNotExist());
    }

    // ---- helpers

    @Test
    @DisplayName("Inbox lists conversations in every sort order, UPDATED and RECENT included (no :now in their query)")
    void theInboxListsInEverySortOrder() throws Exception {
        UUID conversation = openAsCustomer(alice, null, "Cho em hoi don nay");
        for (String sort : List.of("UPDATED", "RECENT", "PRIORITY", "WAITING_LONGEST")) {
            String inbox = body(perform(Role.SALES_MANAGER, manager, get(STAFF + "?page=0&size=50&sort=" + sort))
                    .andExpect(status().isOk()));
            assertThat(inbox).as("sort=" + sort).contains(conversation.toString());
        }
        perform(Role.SALES_MANAGER, manager, get(STAFF + "?page=0&size=50&sort=RECENT&overdue=true"))
                .andExpect(status().isOk());
        perform(Role.SALES_MANAGER, manager, get(STAFF + "?page=0&size=50&sort=UPDATED&overdue=true"))
                .andExpect(status().isOk());
        perform(Role.SALES_MANAGER, manager, get(STAFF + "?page=0&size=50")).andExpect(status().isOk());
    }

    @Test
    @DisplayName("SORT-COL-0303: the inbox and every tab of it list the conversation changed last first by default")
    void theInboxDefaultsToTheRowChangedLastFirst() throws Exception {
        UUID first = openAsCustomer(alice, null, "Cho em hoi don thu nhat");
        UUID second = openAsCustomer(bob, null, "Cho em hoi don thu hai");
        claim(sales, first);
        reply(sales, first, "Da em nhan", null).andExpect(status().isCreated());
        // The change that is no message: it moves the second conversation, whose last message is the older one.
        claim(sales, second);

        for (String tab : List.of("", "?mine=true", "?unassigned=false", "?sort=UPDATED&mine=true")) {
            String url = STAFF + tab + (tab.contains("?") ? "&" : "?") + "page=0&size=50";
            assertThat(ids(perform(Role.SALES_STAFF, sales, get(url))))
                    .as("tab %s", tab.isEmpty() ? "all" : tab).containsSubsequence(second, first);
        }
        // Each row says the key the list is ordered by, and the list never rises along it.
        JsonNode items = json.readTree(body(perform(Role.SALES_STAFF, sales, get(STAFF + "?mine=true&page=0&size=50")
                .param("sort", "UPDATED")).andExpect(status().isOk()))).path("data").path("items");
        for (int i = 1; i < items.size(); i++) {
            assertThat(java.time.Instant.parse(items.get(i - 1).path("modifiedOrCreatedAt").asText()))
                    .isAfterOrEqualTo(java.time.Instant.parse(items.get(i).path("modifiedOrCreatedAt").asText()));
        }
        assertThat(items.get(0).path("modifiedOrCreatedAt").isMissingNode()).isFalse();
        // The other orders stay available and keep their own meaning: RECENT is the last message, not the last change.
        assertThat(ids(perform(Role.SALES_STAFF, sales, get(STAFF + "?mine=true&sort=RECENT&page=0&size=50"))))
                .containsSubsequence(first, second);

        // A change to the first one - a note - puts it back on top of the default list.
        perform(Role.SALES_STAFF, sales, post(STAFF + "/" + first + "/notes").contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"Ghi chu noi bo\"}")).andExpect(status().isCreated());
        assertThat(ids(perform(Role.SALES_STAFF, sales, get(STAFF + "?mine=true&page=0&size=50"))))
                .containsSubsequence(first, second);
    }

    private List<UUID> ids(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        List<UUID> ids = new java.util.ArrayList<>();
        json.readTree(body(result.andExpect(status().isOk()))).path("data").path("items")
                .forEach(item -> ids.add(UUID.fromString(item.path("id").asText())));
        return ids;
    }

    private void name(UUID user, String fullName) {
        tx.executeWithoutResult(s -> jdbc.update("UPDATE identity.app_user SET full_name = ? WHERE id = ?", fullName,
                user));
    }

    private Portal portal(StaffFixtures people) {
        UUID account = people.staff("CUSTOMER");
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        return new Portal(customer, account);
    }

    private UUID order(UUID customer) {
        UUID order = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount,
                    currency, placed_at, version, created_at, hold_reason)
                VALUES (?, ?, ?, ?, 'ON_HOLD', 1000, 'VND', NOW(), 0, NOW(), 'CREDIT')""", order,
                "SO-20991231-%06d".formatted(ThreadLocalRandom.current().nextInt(1_000_000)), customer,
                UUID.randomUUID()));
        return order;
    }

    private UUID openAsCustomer(Portal who, UUID order, String text) throws Exception {
        String context = order == null ? "" : "\"contextKind\":\"ORDER\",\"contextId\":\"" + order + "\",";
        String first = text == null ? "" : "\"text\":\"" + text + "\",";
        String answer = body(http.asCustomer(who.account(), post(MINE).contentType(MediaType.APPLICATION_JSON)
                .content("{" + context + first + "\"subject\":\"Hoi Sale\"}")).andExpect(status().isCreated()));
        return UUID.fromString(json.readTree(answer).path("data").path("id").asText());
    }

    private void claim(UUID agent, UUID conversation) throws Exception {
        perform(Role.SALES_STAFF, agent, post(STAFF + "/" + conversation + "/claim")).andExpect(status().isOk());
    }

    private org.springframework.test.web.servlet.ResultActions reply(UUID agent, UUID conversation, String text,
                                                                     String clientId) throws Exception {
        return perform(Role.SALES_STAFF, agent, post(STAFF + "/" + conversation + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content(message(text, clientId)));
    }

    private org.springframework.test.web.servlet.ResultActions send(Portal who, UUID conversation, String text,
                                                                    String clientId) throws Exception {
        return http.asCustomer(who.account(), post(MINE + "/" + conversation + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content(message(text, clientId)));
    }

    private org.springframework.test.web.servlet.ResultActions move(UUID agent, UUID conversation, String target,
                                                                    String reason) throws Exception {
        String why = reason == null ? "" : ",\"reason\":\"" + reason + "\"";
        return perform(Role.SALES_STAFF, agent, post(STAFF + "/" + conversation + "/status")
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"" + target + "\"" + why + "}"));
    }

    private org.springframework.test.web.servlet.ResultActions perform(Role role, UUID user,
                                                                       MockHttpServletRequestBuilder request)
            throws Exception {
        return http.asRole(role, user, request);
    }

    private String statusOf(UUID conversation) {
        return jdbc.queryForObject("SELECT status FROM chat.conversation WHERE id = ?", String.class, conversation);
    }

    private static String message(String text, String clientId) {
        return "{\"text\":\"" + text + "\"" + (clientId == null ? "" : ",\"clientMessageId\":\"" + clientId + "\"")
                + "}";
    }

    private static String body(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }
}
