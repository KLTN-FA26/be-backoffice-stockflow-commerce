package com.stockflow.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Chat by deal, option A (2026-12-05), over HTTP with the real security chain and database: a message names its deal
 * or takes the deal of the message it quotes; a deal named is checked against the conversation (another customer's,
 * another project's, or for the customer one not sent yet, is not found); Sales who steer the conversation tag a
 * message of no deal afterwards, once, logged; each side reads the thread filtered by a deal or the design topic, and
 * the conversation's deals with their counts and their dossier - the customer never a deal or a number not sent.
 *
 * <p>Same context as the other {@code ConfirmedOrders} HTTP tests (signing stores a scan, so no upload inspection).</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class ChatDealIntegrationTest {

    private static final String MINE = "/api/v1/chat/me/conversations";
    private static final String STAFF = "/api/v1/chat/conversations";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired ApplicationContext context;

    private SecuredMvc http;
    private StaffFixtures people;
    private Portal alice;
    private Portal bob;
    private UUID sales;

    private record Portal(UUID customer, UUID account) {
    }

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        people = new StaffFixtures(jdbc, tx, entityManager);
        alice = portal(ReferenceRows::customer);
        bob = portal(ReferenceRows::customer);
        sales = people.staff("SALES_STAFF");
    }

    @Test
    @DisplayName("a deal named is the conversation's customer's and project's, and one the customer was sent; a reply "
            + "takes the deal of what it quotes; a customer quotes no note and a text to the customer quotes none")
    void sendingInADeal() throws Exception {
        UUID project = project(alice, "Du an deal");
        UUID sent = quote(alice, project, "SENT", true);
        UUID draft = quote(alice, project, "DRAFT", false);
        UUID otherProject = quote(alice, project(alice, "Du an khac"), "SENT", true);
        UUID bobs = quote(bob, project(bob, "Du an Bob"), "SENT", true);
        UUID conversation = open(alice, project);

        JsonNode asked = data(customerSends(conversation, "{\"text\":\"Bao gia nay giao khi nao?\",\"deal\":\"" + sent
                + "\"}").andExpect(status().isCreated()));
        assertThat(asked.path("deal").path("key").asText()).isEqualTo(sent.toString());
        assertThat(asked.path("deal").path("quoteNumber").asText()).isEqualTo(number(sent));
        assertThat(asked.path("deal").path("label").asText()).isEqualTo(number(sent));
        for (UUID refused : List.of(draft, otherProject, bobs)) {
            customerSends(conversation, "{\"text\":\"x\",\"deal\":\"" + refused + "\"}")
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CHAT_DEAL_NOT_FOUND"));
        }
        customerSends(conversation, "{\"text\":\"x\",\"deal\":\"QT-1\"}")
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CHAT_DEAL_NOT_FOUND"));

        // A reply takes the deal of the message it quotes, whatever else it names.
        JsonNode reply = data(customerSends(conversation, "{\"text\":\"Them 1 cau\",\"replyToId\":\""
                + asked.path("id").asText() + "\",\"deal\":\"DESIGN\"}").andExpect(status().isCreated()));
        assertThat(reply.path("replyTo").path("id").asText()).isEqualTo(asked.path("id").asText());
        assertThat(reply.path("replyTo").path("excerpt").asText()).isEqualTo("Bao gia nay giao khi nao?");
        assertThat(reply.path("deal").path("key").asText()).isEqualTo(sent.toString());
        assertThat(jdbc.queryForObject("SELECT deal_quote_id FROM chat.message WHERE id = ?", UUID.class,
                UUID.fromString(reply.path("id").asText()))).isEqualTo(sent);

        // The staff: a note of the deal, quoting the customer; the staff may name a draft's deal.
        claim(conversation);
        JsonNode note = data(http.asRole(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/notes")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"Kiem tra kho\",\"replyToId\":\""
                        + asked.path("id").asText() + "\"}")).andExpect(status().isCreated()));
        assertThat(note.path("deal").path("key").asText()).isEqualTo(sent.toString());
        JsonNode draftNote = data(http.asRole(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/notes")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"Ban nhap\",\"deal\":\"" + draft
                        + "\"}")).andExpect(status().isCreated()));
        assertThat(draftNote.path("deal").path("quoteNumber").asText()).isEqualTo(number(draft));
        http.asRole(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"Da kiem tra\",\"replyToId\":\""
                        + note.path("id").asText() + "\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        customerSends(conversation, "{\"text\":\"x\",\"replyToId\":\"" + note.path("id").asText() + "\"}")
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CHAT_MESSAGE_NOT_FOUND"));
        JsonNode answer = data(http.asRole(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"Tuan sau a\",\"replyToId\":\""
                        + reply.path("id").asText() + "\"}")).andExpect(status().isCreated()));
        assertThat(answer.path("deal").path("key").asText()).isEqualTo(sent.toString());
        assertThat(answer.path("replyTo").path("senderType").asText()).isEqualTo("CUSTOMER");

        // The design topic is no deal.
        JsonNode design = data(customerSends(conversation, "{\"text\":\"Doi mau logo\",\"deal\":\"design\"}")
                .andExpect(status().isCreated()));
        assertThat(design.path("deal").path("key").asText()).isEqualTo("DESIGN");
        assertThat(design.path("deal").path("design").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("a retried send answers with the message the first attempt stored, even once its deal is no longer "
            + "one the customer sees; a new message naming that deal is refused")
    void retryAfterTheDealWentOutOfSight() throws Exception {
        UUID project = project(alice, "Du an thu lai");
        UUID quote = quote(alice, project, "SENT", true);
        UUID conversation = open(alice, project);
        String body = "{\"text\":\"Gia nay con khong?\",\"clientMessageId\":\"retry-deal-1\",\"deal\":\"" + quote
                + "\"}";
        JsonNode first = data(customerSends(conversation, body).andExpect(status().isCreated()));
        assertThat(first.path("deal").path("key").asText()).isEqualTo(quote.toString());

        // The quote leaves the customer's sight (taken back before it was ever sent, as far as the portal goes).
        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.quote SET status = 'DRAFT', sent_at = NULL, "
                + "sent_by = NULL WHERE id = ?", quote));

        JsonNode retried = data(customerSends(conversation, body).andExpect(status().isCreated()));
        assertThat(retried.path("id").asText()).isEqualTo(first.path("id").asText());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.message WHERE conversation_id = ? AND "
                + "client_message_id = 'retry-deal-1'", Long.class, conversation)).isEqualTo(1L);
        customerSends(conversation, "{\"text\":\"Gia nay con khong?\",\"clientMessageId\":\"retry-deal-2\","
                + "\"deal\":\"" + quote + "\"}")
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CHAT_DEAL_NOT_FOUND"));
    }

    @Test
    @DisplayName("Sales who steer the conversation tag a message of no deal afterwards, once (the same tag again "
            + "changes nothing), logged MESSAGE_TAGGED; the customer tags nothing; a card or a tagged message is not "
            + "tagged; the customer reads a draft's tag as no deal")
    void taggingLater() throws Exception {
        UUID project = project(alice, "Du an gan");
        UUID sent = quote(alice, project, "SENT", true);
        UUID draft = quote(alice, project, "DRAFT", false);
        UUID conversation = open(alice, project);
        UUID first = UUID.fromString(data(http.asCustomer(alice.account(), get(MINE + "/" + conversation
                + "/messages")).andExpect(status().isOk())).path("items").get(0).path("id").asText());
        UUID second = UUID.fromString(data(customerSends(conversation, "{\"text\":\"Con mot cau\"}")
                .andExpect(status().isCreated())).path("id").asText());

        http.asRole(Role.SALES_STAFF, sales, tagging(conversation, first, sent))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("CHAT_NOT_ASSIGNEE"));
        http.asCustomer(alice.account(), tagging(conversation, first, sent)).andExpect(status().isForbidden());
        claim(conversation);
        http.asRole(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/messages/" + first + "/deal")
                .contentType(MediaType.APPLICATION_JSON).content("{\"deal\":\" \"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        http.asRole(Role.SALES_STAFF, sales, tagging(conversation, first, quote(bob, project(bob, "B"), "SENT", true)))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CHAT_DEAL_NOT_FOUND"));

        JsonNode tagged = data(http.asRole(Role.SALES_STAFF, sales, tagging(conversation, first, sent))
                .andExpect(status().isOk()));
        assertThat(tagged.path("deal").path("key").asText()).isEqualTo(sent.toString());
        assertThat(tagged.path("body").asText()).as("only the label changes").isNotBlank();
        http.asRole(Role.SALES_STAFF, sales, tagging(conversation, first, sent)).andExpect(status().isOk());
        http.asRole(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/messages/" + first + "/deal")
                .contentType(MediaType.APPLICATION_JSON).content("{\"deal\":\"DESIGN\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_MESSAGE_ALREADY_TAGGED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation_event WHERE conversation_id = ? AND "
                + "type = 'MESSAGE_TAGGED'", Long.class, conversation)).as("logged once").isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform.audit_log WHERE resource_type = 'chat-message' "
                + "AND resource_id = ?", Long.class, first.toString())).as("audited").isPositive();

        for (UUID systemLine : jdbc.queryForList("SELECT id FROM chat.message WHERE conversation_id = ? AND kind = "
                + "'SYSTEM' ORDER BY seq LIMIT 1", UUID.class, conversation)) {
            http.asRole(Role.SALES_STAFF, sales, tagging(conversation, systemLine, sent))
                    .andExpect(status().isBadRequest());
        }

        // A draft's tag: the staff see it, the customer reads no deal on it.
        http.asRole(Role.SALES_STAFF, sales, tagging(conversation, second, draft)).andExpect(status().isOk());
        JsonNode mine = data(http.asCustomer(alice.account(), get(MINE + "/" + conversation + "/messages"))
                .andExpect(status().isOk())).path("items");
        for (JsonNode m : mine) {
            if (m.path("id").asText().equals(second.toString())) {
                assertThat(m.path("deal").isNull() || m.path("deal").isMissingNode()).isTrue();
            }
        }
        JsonNode theirs = data(http.asRole(Role.SALES_STAFF, sales, get(STAFF + "/" + conversation + "/messages"))
                .andExpect(status().isOk())).path("items");
        for (JsonNode m : theirs) {
            if (m.path("id").asText().equals(second.toString())) {
                assertThat(m.path("deal").path("key").asText()).isEqualTo(draft.toString());
            }
        }
    }

    @Test
    @DisplayName("the thread filtered by a deal or the design topic; the conversation's deals with their counts - the "
            + "project's deals with no message too - and the customer's list without the deal never sent")
    void filtersAndDeals() throws Exception {
        UUID project = project(alice, "Du an loc");
        UUID sent = quote(alice, project, "SENT", true);
        UUID quiet = quote(alice, project, "SENT", true);
        UUID draft = quote(alice, project, "DRAFT", false);
        UUID conversation = open(alice, project);
        customerSends(conversation, "{\"text\":\"Mot\",\"deal\":\"" + sent + "\"}").andExpect(status().isCreated());
        customerSends(conversation, "{\"text\":\"Hai\",\"deal\":\"" + sent + "\"}").andExpect(status().isCreated());
        customerSends(conversation, "{\"text\":\"Logo\",\"deal\":\"DESIGN\"}").andExpect(status().isCreated());
        claim(conversation);
        http.asRole(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/notes")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"Nhap\",\"deal\":\"" + draft + "\"}"))
                .andExpect(status().isCreated());

        assertThat(texts(http.asCustomer(alice.account(), get(MINE + "/" + conversation + "/messages")
                .param("deal", sent.toString())))).containsExactly("Hai", "Mot");
        assertThat(texts(http.asCustomer(alice.account(), get(MINE + "/" + conversation + "/messages")
                .param("deal", "DESIGN")))).containsExactly("Logo");
        assertThat(texts(http.asRole(Role.SALES_STAFF, sales, get(STAFF + "/" + conversation + "/messages")
                .param("deal", draft.toString())))).containsExactly("Nhap");
        http.asCustomer(alice.account(), get(MINE + "/" + conversation + "/messages").param("deal", draft.toString()))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CHAT_DEAL_NOT_FOUND"));
        http.asCustomer(bob.account(), get(MINE + "/" + conversation + "/deals")).andExpect(status().isNotFound());

        JsonNode staff = data(http.asRole(Role.SALES_STAFF, sales, get(STAFF + "/" + conversation + "/deals"))
                .andExpect(status().isOk()));
        assertThat(keys(staff)).contains(sent.toString(), quiet.toString(), draft.toString());
        assertThat(deal(staff, sent).path("messageCount").asLong()).isEqualTo(2L);
        assertThat(deal(staff, quiet).path("messageCount").asLong()).as("a project's deal with no message")
                .isZero();
        assertThat(deal(staff, draft).path("messageCount").asLong()).isEqualTo(1L);
        assertThat(staff.path("design").path("messageCount").asLong()).isEqualTo(1L);
        assertThat(keys(staff).get(0)).as("the latest deal first").isEqualTo(draft.toString());
        long staffTotal = staff.path("total").asLong();
        assertThat(staffTotal).isEqualTo(jdbc.queryForObject("SELECT count(*) FROM chat.message WHERE "
                + "conversation_id = ?", Long.class, conversation));

        JsonNode mine = data(http.asCustomer(alice.account(), get(MINE + "/" + conversation + "/deals"))
                .andExpect(status().isOk()));
        assertThat(keys(mine)).contains(sent.toString(), quiet.toString()).doesNotContain(draft.toString());
        assertThat(deal(mine, sent).path("quote").path("number").asText()).isEqualTo(number(sent));
        assertThat(mine.path("total").asLong()).as("no note counted").isEqualTo(jdbc.queryForObject("SELECT "
                + "count(*) FROM chat.message WHERE conversation_id = ? AND visibility = 'CUSTOMER'", Long.class,
                conversation)).isLessThan(staffTotal);
    }

    @Test
    @DisplayName("an order of no quote is a deal of its own, keyed by the order; its cards carry it; the dossier groups "
            + "its order, contract, installments paid of total, shipping and invoices on both sides")
    void orderDealDossier() throws Exception {
        ConfirmedOrders orders = new ConfirmedOrders(context);
        var sku = CustomerSkuRows.issue(jdbc, tx, entityManager, alice.customer(), 50);
        ConfirmedOrders.Confirmed confirmed = orders.confirmed(alice.customer(),
                ConfirmedOrders.Line.cartons(sku, 10, 40_000));
        UUID conversation = open(alice, null);
        // The fixture made its salesperson the customer's owner: the one who reads the customer's conversations.
        UUID owner = orders.sales().userId();

        JsonNode sent = data(customerSends(conversation, "{\"text\":\"Don nay\",\"deal\":\"" + confirmed.orderId()
                + "\"}").andExpect(status().isCreated()));
        assertThat(sent.path("deal").path("key").asText()).isEqualTo(confirmed.orderId().toString());
        assertThat(sent.path("deal").path("orderNumber").asText()).isEqualTo(confirmed.orderNumber());
        assertThat(sent.path("deal").path("quoteId").isNull() || sent.path("deal").path("quoteId").isMissingNode())
                .isTrue();

        for (boolean customer : new boolean[]{true, false}) {
            JsonNode deals = data((customer ? http.asCustomer(alice.account(), get(MINE + "/" + conversation
                    + "/deals")) : http.asRole(Role.SALES_STAFF, owner, get(STAFF + "/" + conversation + "/deals")))
                    .andExpect(status().isOk()));
            JsonNode row = deal(deals, confirmed.orderId());
            assertThat(row.path("messageCount").asLong()).isGreaterThanOrEqualTo(1L);
            assertThat(row.path("order").path("number").asText()).isEqualTo(confirmed.orderNumber());
            assertThat(row.path("contract").path("number").asText()).isEqualTo(confirmed.contractNumber());
            assertThat(row.path("installments").path("paid").asInt()).isEqualTo(1);
            assertThat(row.path("installments").path("total").asInt()).isEqualTo(1);
            assertThat(row.path("shipping").path("shipments").isArray()).isTrue();
            assertThat(row.path("invoices").isArray()).isTrue();
        }
        // The contract card the signing posted belongs to the order's deal.
        assertThat(jdbc.queryForList("SELECT deal_order_id FROM chat.message WHERE conversation_id = ? AND "
                + "card_kind = 'CONTRACT'", UUID.class, conversation)).allMatch(confirmed.orderId()::equals);
    }

    // ---- helpers

    private interface CustomerRow {
        UUID create(EntityManager entityManager);
    }

    private Portal portal(CustomerRow row) {
        UUID account = people.staff("CUSTOMER");
        UUID customer = tx.execute(s -> row.create(entityManager));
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

    private UUID quote(Portal who, UUID project, String status, boolean sent) {
        UUID quote = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, revision, valid_until,
                    version, created_at, project_id, sent_at, sent_by)
                VALUES (?, ?, ?, ?, ?, 1, NOW() + interval '7 days', 0, NOW(), ?, ?, ?)""", quote,
                "QT-DEAL-" + quote.toString().substring(24), UUID.randomUUID(), who.customer(), status, project,
                sent ? Timestamp.from(Instant.now()) : null, sent ? sales : null));
        return quote;
    }

    private static String number(UUID quote) {
        return "QT-DEAL-" + quote.toString().substring(24);
    }

    private UUID open(Portal who, UUID project) throws Exception {
        String request = project == null ? "{\"text\":\"Xin chao\"}"
                : "{\"contextKind\":\"DESIGN_PROJECT\",\"contextId\":\"" + project + "\",\"text\":\"Ve du an\"}";
        return UUID.fromString(data(http.asCustomer(who.account(), post(MINE).contentType(MediaType.APPLICATION_JSON)
                .content(request)).andExpect(status().isCreated())).path("id").asText());
    }

    private void claim(UUID conversation) throws Exception {
        http.asRole(Role.SALES_STAFF, sales, post(STAFF + "/" + conversation + "/claim")).andExpect(status().isOk());
    }

    private ResultActions customerSends(UUID conversation, String body) throws Exception {
        return http.asCustomer(alice.account(), post(MINE + "/" + conversation + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder tagging(
            UUID conversation, UUID message, UUID deal) {
        return post(STAFF + "/" + conversation + "/messages/" + message + "/deal")
                .contentType(MediaType.APPLICATION_JSON).content("{\"deal\":\"" + deal + "\"}");
    }

    private List<String> texts(ResultActions result) throws Exception {
        List<String> texts = new ArrayList<>();
        data(result.andExpect(status().isOk())).path("items").forEach(m -> texts.add(m.path("body").asText()));
        return texts;
    }

    private static List<String> keys(JsonNode deals) {
        List<String> keys = new ArrayList<>();
        deals.path("deals").forEach(d -> keys.add(d.path("key").asText()));
        return keys;
    }

    private static JsonNode deal(JsonNode deals, UUID key) {
        for (JsonNode d : deals.path("deals")) {
            if (d.path("key").asText().equals(key.toString())) {
                return d;
            }
        }
        throw new AssertionError("no deal " + key + " in " + deals);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }
}
