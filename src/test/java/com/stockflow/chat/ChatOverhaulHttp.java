package com.stockflow.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The chat overhaul's integration tests' shared steps (CHAT-HOP-DONG §3.7) over the real security chain and database:
 * a customer with a portal account and a name a bell must never carry, conversations opened, claimed and answered over
 * HTTP, and reads of what the database holds.
 */
final class ChatOverhaulHttp {

    static final String MINE = "/api/v1/chat/me/conversations";
    static final String STAFF = "/api/v1/chat/conversations";

    /** A customer, its portal account, and the name it is registered under. */
    record Portal(UUID customer, UUID account, String name) {

        String code() {
            return CustomerSummary.codeOf(customer, null);
        }
    }

    private final SecuredMvc http;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final EntityManager entityManager;
    private final ObjectMapper json;
    final StaffFixtures people;

    ChatOverhaulHttp(SecuredMvc http, JdbcTemplate jdbc, TransactionTemplate tx, EntityManager entityManager,
                     ObjectMapper json) {
        this.http = http;
        this.jdbc = jdbc;
        this.tx = tx;
        this.entityManager = entityManager;
        this.json = json;
        this.people = new StaffFixtures(jdbc, tx, entityManager);
    }

    Portal portal() {
        UUID account = people.staff("CUSTOMER");
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        String name = "Cong ty Hoa Sen " + ThreadLocalRandom.current().nextInt(1_000_000);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ?, full_name = ? WHERE id = ?",
                account, name, customer));
        return new Portal(customer, account, name);
    }

    UUID order(UUID customer) {
        UUID order = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount,
                    currency, placed_at, version, created_at, hold_reason)
                VALUES (?, ?, ?, ?, 'ON_HOLD', 1000, 'VND', NOW(), 0, NOW(), 'CREDIT')""", order,
                "SO-20991231-%06d".formatted(ThreadLocalRandom.current().nextInt(1_000_000)), customer,
                UUID.randomUUID()));
        return order;
    }

    /** The customer opens a conversation; {@code body} is the request's JSON. */
    ResultActions open(Portal who, String body) throws Exception {
        return http.asCustomer(who.account(), post(MINE).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    UUID openGeneral(Portal who, String text) throws Exception {
        return id(open(who, "{\"subject\":\"Hoi Sale\",\"text\":\"" + text + "\"}").andExpect(status().isCreated()));
    }

    /**
     * Another open conversation of the customer. A fresh general one is no more (owner decision Q8, V20270301000800:
     * one open general conversation per customer, one per design project): it is the conversation of a new project.
     */
    UUID openFresh(Portal who, String subject) throws Exception {
        return id(open(who, "{\"contextKind\":\"DESIGN_PROJECT\",\"contextId\":\"" + project(who)
                + "\",\"subject\":\"" + subject + "\",\"text\":\"" + subject + "\"}")
                .andExpect(status().isCreated()));
    }

    /** A new design project of the customer. */
    UUID project(Portal who) {
        UUID project = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                VALUES (?, ?, ?, ?, 'ACTIVE', NOW())""", project, who.customer(), who.account(),
                "Du an " + project.toString().substring(24)));
        return project;
    }

    /** A conversation the customer opened, taken and answered by {@code agent}: ACTIVE. */
    UUID active(Portal who, UUID agent) throws Exception {
        UUID conversation = openGeneral(who, "Cho hoi gia");
        claim(agent, conversation);
        reply(agent, conversation, "Chao anh").andExpect(status().isCreated());
        return conversation;
    }

    void claim(UUID agent, UUID conversation) throws Exception {
        staff(Role.SALES_STAFF, agent, post(STAFF + "/" + conversation + "/claim")).andExpect(status().isOk());
    }

    ResultActions reply(UUID agent, UUID conversation, String text) throws Exception {
        return reply(Role.SALES_STAFF, agent, conversation, text);
    }

    ResultActions reply(Role role, UUID agent, UUID conversation, String text) throws Exception {
        return staff(role, agent, post(STAFF + "/" + conversation + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"" + text + "\"}"));
    }

    ResultActions send(Portal who, UUID conversation, String text) throws Exception {
        return http.asCustomer(who.account(), post(MINE + "/" + conversation + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"" + text + "\"}"));
    }

    ResultActions move(Role role, UUID user, UUID conversation, String body) throws Exception {
        return staff(role, user, post(STAFF + "/" + conversation + "/status").contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    ResultActions ask(Role role, UUID user, UUID conversation, UUID assignee, String question, Boolean wait)
            throws Exception {
        return staff(role, user, post(STAFF + "/" + conversation + "/internal-requests")
                .contentType(MediaType.APPLICATION_JSON).content("{\"assigneeId\":\"" + assignee + "\",\"question\":\""
                        + question + "\"" + (wait == null ? "" : ",\"wait\":" + wait) + "}"));
    }

    ResultActions staff(Role role, UUID user, MockHttpServletRequestBuilder request) throws Exception {
        return http.asRole(role, user, request);
    }

    ResultActions customer(Portal who, MockHttpServletRequestBuilder request) throws Exception {
        return http.asCustomer(who.account(), request);
    }

    String statusOf(UUID conversation) {
        return jdbc.queryForObject("SELECT status FROM chat.conversation WHERE id = ?", String.class, conversation);
    }

    /** Every bell {@code user} has, newest last: title and body. */
    List<String> bells(UUID user) {
        return jdbc.queryForList("SELECT title || ' | ' || coalesce(body, '') || ' | ' || coalesce(link, '') FROM"
                + " notification.user_notification WHERE recipient_id = ? ORDER BY created_at", String.class, user);
    }

    UUID id(ResultActions result) throws Exception {
        return UUID.fromString(data(result).path("id").asText());
    }

    JsonNode data(ResultActions result) throws Exception {
        return json.readTree(body(result)).path("data");
    }

    static String body(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
