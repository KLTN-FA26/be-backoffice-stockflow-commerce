package com.stockflow.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.chat.ChatScopeRows.Portal;
import com.stockflow.common.security.Role;
import com.stockflow.support.Await;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Who reads a conversation on the staff side (role screens §C-C, QUYET-DINH A1-A4), over HTTP with the real security
 * chain, the real customer and identity modules and the database: every REST path that carries a conversation (the
 * 18 of recon R2 §1 that are REST, the assistant's two included) answers a salesperson who is neither the customer's
 * owner, nor the owner's cover today, nor the open conversation's agent exactly as for a conversation that does not
 * exist, and leaves it out of every list; the owner, the cover in force, anyone for a customer with no working owner,
 * a chat supervisor and the administrator read; a cover past its last day, a former owner and a colleague whose handed
 * conversation ended stop reading; a note mentions only readers. Only token decoding is stubbed.
 */
@SecuredIntegrationTest
class ChatReadScopeIntegrationTest {

    private static final String MINE = "/api/v1/chat/me/conversations";
    private static final String STAFF = "/api/v1/chat/conversations";
    private static final String NOT_FOUND = "CHAT_CONVERSATION_NOT_FOUND";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired ApplicationContext context;

    private SecuredMvc http;
    private ChatScopeRows rows;
    private UUID owner;
    private UUID otherSales;
    private UUID manager;
    private UUID admin;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        rows = new ChatScopeRows(context);
        owner = rows.staff("SALES_STAFF");
        otherSales = rows.staff("SALES_STAFF");
        manager = rows.staff("SALES_MANAGER");
        admin = rows.staff("SYSTEM_ADMIN");
    }

    // ---------------------------------------------------------------------------------------------------------------
    // A salesperson on another salesperson's customer (C-2, C-4, C-8; A2)
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("C-2 / A2: another salesperson gets 404 CHAT_CONVERSATION_NOT_FOUND on the conversation, its messages, "
            + "its log, a file link and a saved reply's preview - the answer for an id that does not exist")
    void anotherSalespersonGetsNotFoundOnEveryReadPath() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = open(alice, "Hoi gia coc");
        UUID file = rows.attachment(conversation, alice.account());
        UUID canned = cannedResponse(otherSales);

        List<MockHttpServletRequestBuilder> reads = List.of(
                get(STAFF + "/" + conversation),
                get(STAFF + "/" + conversation + "/messages"),
                get(STAFF + "/" + conversation + "/events"),
                get(STAFF + "/" + conversation + "/attachments/" + file + "/link"),
                get(STAFF + "/" + conversation + "/canned-responses/" + canned + "/preview"));
        for (MockHttpServletRequestBuilder read : reads) {
            notFound(as(Role.SALES_STAFF, otherSales, read));
        }
        // The same answer, status and code, as for a conversation that does not exist.
        notFound(as(Role.SALES_STAFF, otherSales, get(STAFF + "/" + UUID.randomUUID())));
        // The owner reads every one of them.
        as(Role.SALES_STAFF, owner, get(STAFF + "/" + conversation)).andExpect(status().isOk());
        as(Role.SALES_STAFF, owner, get(STAFF + "/" + conversation + "/messages")).andExpect(status().isOk());
        as(Role.SALES_STAFF, owner, get(STAFF + "/" + conversation + "/events")).andExpect(status().isOk());
        as(Role.SALES_STAFF, owner, get(STAFF + "/" + conversation + "/attachments/" + file + "/link"))
                .andExpect(status().isOk());
        as(Role.SALES_STAFF, owner, get(STAFF + "/" + conversation + "/canned-responses/" + cannedResponse(owner)
                + "/preview")).andExpect(status().isOk());
    }

    @Test
    @DisplayName("C-4 / A2: another salesperson's note, context, read marker, edit and deletion in it are 404 and "
            + "change nothing")
    void anotherSalespersonGetsNotFoundOnEveryWriteThatReads() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = open(alice, "Don hang cua toi");
        UUID message = firstMessage(conversation);

        notFound(as(Role.SALES_STAFF, otherSales, post(STAFF + "/" + conversation + "/notes")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"Chen ghi chu\"}")));
        notFound(as(Role.SALES_STAFF, otherSales, post(STAFF + "/" + conversation + "/contexts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"kind\":\"ORDER\",\"id\":\"" + UUID.randomUUID() + "\"}")));
        notFound(as(Role.SALES_STAFF, otherSales, post(STAFF + "/" + conversation + "/read")));
        notFound(as(Role.SALES_STAFF, otherSales, patch(STAFF + "/" + conversation + "/messages/" + message)
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"Sua\"}")));
        notFound(as(Role.SALES_STAFF, otherSales, delete(STAFF + "/" + conversation + "/messages/" + message)));

        assertThat(rows.count("SELECT count(*) FROM chat.message WHERE conversation_id = ? AND kind = 'INTERNAL_NOTE'",
                conversation)).as("no note stored").isZero();
        assertThat(rows.count("SELECT count(*) FROM chat.participant_read WHERE conversation_id = ? AND user_id = ?",
                conversation, otherSales)).as("no read marker").isZero();
        assertThat(rows.count("SELECT count(*) FROM chat.message WHERE id = ? AND edited_at IS NULL AND deleted_at"
                + " IS NULL", message)).as("the message untouched").isEqualTo(1L);
    }

    @Test
    @DisplayName("C-8: the assistant's reply draft and summary of another salesperson's conversation are 404, before "
            + "any model is asked")
    void theAssistantRefusesAConversationTheCallerMayNotRead() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = open(alice, "Khi nao giao hang?");

        notFound(as(Role.SALES_STAFF, otherSales, post("/api/v1/assistant/chat/conversations/" + conversation
                + "/reply-draft").contentType(MediaType.APPLICATION_JSON).content("{\"instruction\":\"tra loi\"}")));
        notFound(as(Role.SALES_STAFF, otherSales, post("/api/v1/assistant/chat/conversations/" + conversation
                + "/summary")));
        // The owner's draft and summary are AssistantSalesIntegrationTest's, with a scripted model.
    }

    @Test
    @DisplayName("BLOCKER-1: the agent left on an ended conversation of a customer moved away gets 404 on claim and on "
            + "assignment - not the conversation's detail with the new owner's note in it - and changes nothing")
    void theAgentLeftOnAnEndedConversationGetsNotFoundOnClaimAndAssignment() throws Exception {
        Portal alice = owned(owner);
        UUID ended = open(alice, "Lan truoc");
        reply(owner, ended, "Da xong");
        move(owner, ended, "RESOLVED");
        rows.change(alice, otherSales, manager);
        String note = "Ghi chu sau khi chuyen " + UUID.randomUUID();
        as(Role.SALES_STAFF, otherSales, post(STAFF + "/" + ended + "/notes").contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"" + note + "\"}")).andExpect(status().isCreated());
        assertThat(rows.agentOf(ended)).as("an ended one stays with its agent").isEqualTo(owner);
        notFound(as(Role.SALES_STAFF, owner, get(STAFF + "/" + ended)));

        String claimed = body(notFound(as(Role.SALES_STAFF, owner, post(STAFF + "/" + ended + "/claim"))));
        String handed = body(notFound(as(Role.SALES_STAFF, owner, post(STAFF + "/" + ended + "/assignment")
                .contentType(MediaType.APPLICATION_JSON).content("{\"agentId\":\"" + otherSales + "\"}"))));

        assertThat(claimed).doesNotContain(note).doesNotContain(alice.customer().toString());
        assertThat(handed).doesNotContain(note).doesNotContain(alice.customer().toString());
        assertThat(rows.agentOf(ended)).as("not handed on").isEqualTo(owner);
        assertThat(rows.statusOf(ended)).isEqualTo("RESOLVED");
    }

    @Test
    @DisplayName("BLOCKER-1 / MINOR-2: every staff write on a conversation the caller may not read is 404 - answering, "
            + "a file, a card, a transfer card, a status, a hand-over, taking it - whether it is open or ended, saying "
            + "nothing of its status, its agent or its owner, and changing nothing")
    void everyStaffWriteOnAConversationTheCallerMayNotReadIsNotFound() throws Exception {
        Portal alice = owned(owner);
        UUID active = open(alice, "Dang hoi");
        UUID ended = open(alice, "Da dong");
        reply(owner, ended, "Xong a");
        move(owner, ended, "RESOLVED");
        long messagesBefore = rows.count("SELECT count(*) FROM chat.message WHERE conversation_id IN (?, ?)", active,
                ended);

        for (UUID conversation : List.of(active, ended)) {
            String statusBefore = rows.statusOf(conversation);
            List<MockHttpServletRequestBuilder> writes = List.of(
                    post(STAFF + "/" + conversation + "/messages").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"text\":\"Chen ngang\"}"),
                    multipart(STAFF + "/" + conversation + "/attachments")
                            .file(new MockMultipartFile("file", "a.png", "image/png", new byte[] {1, 2, 3})),
                    post(STAFF + "/" + conversation + "/cards/" + UUID.randomUUID() + "/actions")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"action\":\"CREATE_QUOTE\"}"),
                    post(STAFF + "/" + conversation + "/cards/transfer-details")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"installmentId\":\"" + UUID.randomUUID() + "\"}"),
                    post(STAFF + "/" + conversation + "/status").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"WAITING_ON_CUSTOMER\"}"),
                    post(STAFF + "/" + conversation + "/status").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"ACTIVE\"}"),
                    post(STAFF + "/" + conversation + "/assignment").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"agentId\":\"" + otherSales + "\"}"),
                    post(STAFF + "/" + conversation + "/claim"));
            for (MockHttpServletRequestBuilder write : writes) {
                String answer = body(notFound(as(Role.SALES_STAFF, otherSales, write)));
                assertThat(answer).as("nothing of the conversation in the refusal")
                        .doesNotContain(statusBefore).doesNotContain(owner.toString())
                        .doesNotContain(alice.customer().toString());
            }
            assertThat(rows.agentOf(conversation)).isEqualTo(owner);
            assertThat(rows.statusOf(conversation)).isEqualTo(statusBefore);
        }
        assertThat(rows.count("SELECT count(*) FROM chat.message WHERE conversation_id IN (?, ?)", active, ended))
                .as("nothing posted").isEqualTo(messagesBefore);
        // Q1: a queued conversation of a customer another salesperson owns is 404 too - case 18's 409 would name the
        // owner of a conversation the caller may not know exists.
        UUID queued = rows.queued(alice);
        String claimed = body(notFound(as(Role.SALES_STAFF, otherSales, post(STAFF + "/" + queued + "/claim"))));
        assertThat(claimed).doesNotContain(owner.toString()).doesNotContain("CUSTOMER_UNASSIGNED_CLAIM_ONLY");
        assertThat(rows.statusOf(queued)).as("the refused claim took nothing").isEqualTo("QUEUED");
        // The agent in charge still answers.
        reply(owner, active, "Em day a");
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Lists (C-1, C-3)
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("C-1 / C-3: another salesperson's customer's conversations are absent from the queue, the search, the "
            + "badge's queue and the customer panel, whose documents stay")
    void anotherSalespersonsConversationsAreAbsentFromEveryList() throws Exception {
        Portal alice = owned(owner);
        String word = "Zq" + Long.toString(ThreadLocalRandom.current().nextLong(1L << 40), 36);
        UUID conversation = open(alice, "Hoi ve " + word);
        long queuedBefore = queued(otherSales);
        rows.queued(alice);

        total(as(Role.SALES_STAFF, otherSales, get(STAFF).param("customerId", alice.customer().toString())), 0);
        total(as(Role.SALES_STAFF, otherSales, get(STAFF).param("customerId", alice.customer().toString())
                .param("status", "QUEUED", "ASSIGNED", "ACTIVE", "RESOLVED")), 0);
        total(as(Role.SALES_STAFF, otherSales, get("/api/v1/chat/search").param("q", word)), 0);
        total(as(Role.SALES_STAFF, otherSales, get("/api/v1/chat/search").param("q", word)
                .param("conversationId", conversation.toString())), 0);
        assertThat(queued(otherSales)).as("the queued conversation of an owned customer is not theirs to count")
                .isEqualTo(queuedBefore);
        // The review of 2026-12-03: the panel beside a conversation is no side door into another salesperson's
        // customer either - it answers as for one that does not exist.
        as(Role.SALES_STAFF, otherSales, get("/api/v1/chat/customers/" + alice.customer() + "/overview"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_NOT_FOUND"));

        // The owner's lists hold them.
        total(as(Role.SALES_STAFF, owner, get(STAFF).param("customerId", alice.customer().toString())), 2);
        total(as(Role.SALES_STAFF, owner, get("/api/v1/chat/search").param("q", word)), 1);
        as(Role.SALES_STAFF, owner, get("/api/v1/chat/customers/" + alice.customer() + "/overview"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.conversations.length()").value(2));
    }

    @Test
    @DisplayName("C-1 / C-3: GET /conversations?mine=true&unread=true counts exactly the conversations "
            + "/unread-count counts, an ended one with an unread message included")
    void theUnreadInboxMatchesTheBadge() throws Exception {
        Portal alice = owned(owner);
        UUID waiting = open(alice, "Chua ai doc");
        UUID read = open(alice, "Da doc roi");
        as(Role.SALES_STAFF, owner, post(STAFF + "/" + read + "/read")).andExpect(status().isOk());
        UUID resolved = open(alice, "Se dong");
        reply(owner, resolved, "Xong a");
        move(owner, resolved, "RESOLVED");   // the system's satisfaction card is unread for the owner

        JsonNode badge = data(as(Role.SALES_STAFF, owner, get("/api/v1/chat/unread-count")));
        JsonNode unread = data(as(Role.SALES_STAFF, owner, get(STAFF).param("mine", "true").param("unread", "true")));

        assertThat(unread.path("totalElements").asLong()).isEqualTo(badge.path("conversations").asLong());
        assertThat(ids(unread)).contains(waiting, resolved).doesNotContain(read);
    }

    @Test
    @DisplayName("BN-5: awaitingReply lists the open conversations the caller answers for - assigned to them, or of a "
            + "customer they own or cover - with a message from the customer they have not read; a colleague's note, "
            + "a system line, an ended one and an unowned customer's do not count; the tile's count is the list's")
    void theAwaitingReplyTileCountsOnlyCustomersWaitingOnTheCaller() throws Exception {
        UUID absent = rows.staff("SALES_STAFF");
        Portal alice = owned(owner);
        UUID asked = open(alice, "Khach dang hoi");
        UUID noted = open(alice, "Da tra loi");
        reply(owner, noted, "Em tra loi roi");
        as(Role.SALES_MANAGER, manager, post(STAFF + "/" + noted + "/notes").contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"Nho xem lai gia\"}")).andExpect(status().isCreated());
        UUID ended = open(alice, "Se dong");
        reply(owner, ended, "Xong a");
        move(owner, ended, "RESOLVED");
        Portal carol = owned(absent);
        UUID covered = open(carol, "Khach cua nguoi nghi");
        rows.cover(absent, owner);
        assertThat(rows.agentOf(covered)).as("still the absent owner's").isEqualTo(absent);
        Portal dave = owned(otherSales);
        UUID handed = open(dave, "Nho dong nghiep");
        as(Role.SALES_STAFF, otherSales, post(STAFF + "/" + handed + "/assignment")
                .contentType(MediaType.APPLICATION_JSON).content("{\"agentId\":\"" + owner + "\"}"))
                .andExpect(status().isOk());
        Portal bob = rows.portal();
        UUID unowned = open(bob, "Chua ai nhan");

        JsonNode tile = data(as(Role.SALES_STAFF, owner, get(STAFF).param("awaitingReply", "true")
                .param("page", "0").param("size", "1")));
        JsonNode list = data(as(Role.SALES_STAFF, owner, get(STAFF).param("awaitingReply", "true")
                .param("size", "100")));
        JsonNode unread = data(as(Role.SALES_STAFF, owner, get(STAFF).param("mine", "true").param("unread", "true")
                .param("size", "100")));

        assertThat(ids(list)).containsExactlyInAnyOrder(asked, covered, handed);
        assertThat(tile.path("totalElements").asLong()).as("the tile's count is the list's")
                .isEqualTo(list.path("totalElements").asLong()).isEqualTo(ids(list).size());
        assertThat(ids(unread)).as("the badge's unread keeps every unread line").contains(noted, ended)
                .doesNotContain(unowned);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Who reads (A1, A3)
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("C-C / A3: a customer with no working owner is every salesperson's to read - all its conversations, "
            + "ended ones included")
    void anyoneReadsAnUnownedCustomersConversations() throws Exception {
        Portal bob = rows.portal();
        UUID ended = open(bob, "Lan truoc");
        as(Role.SALES_MANAGER, manager, post(STAFF + "/" + ended + "/claim")).andExpect(status().isOk());
        reply(Role.SALES_MANAGER, manager, ended, "Da tra loi");
        move(Role.SALES_MANAGER, manager, ended, "RESOLVED");
        UUID queued = open(bob, "Lan nay");
        assertThat(rows.statusOf(queued)).isEqualTo("QUEUED");

        for (UUID conversation : List.of(ended, queued)) {
            as(Role.SALES_STAFF, otherSales, get(STAFF + "/" + conversation)).andExpect(status().isOk());
            as(Role.SALES_STAFF, otherSales, get(STAFF + "/" + conversation + "/messages"))
                    .andExpect(status().isOk());
        }
        total(as(Role.SALES_STAFF, otherSales, get(STAFF).param("customerId", bob.customer().toString())
                .param("status", "QUEUED", "RESOLVED")), 2);
    }

    @Test
    @DisplayName("C-C: the owner and the owner's cover in force read the customer's conversations; a cover past its "
            + "last day does not, except the open one assigned to them, until it ends")
    void aCoverReadsWhileInForceThenOnlyItsOpenAssignedConversation() throws Exception {
        UUID standIn = rows.staff("SALES_STAFF");
        Portal alice = owned(owner);
        UUID ownersOwn = open(alice, "Truoc khi nghi");
        rows.cover(owner, standIn);
        UUID routedToTheCover = open(alice, "Trong luc nghi");
        assertThat(rows.agentOf(routedToTheCover)).as("the cover in force gets the new one").isEqualTo(standIn);

        as(Role.SALES_STAFF, owner, get(STAFF + "/" + ownersOwn)).andExpect(status().isOk());
        as(Role.SALES_STAFF, owner, get(STAFF + "/" + routedToTheCover)).andExpect(status().isOk());
        as(Role.SALES_STAFF, standIn, get(STAFF + "/" + ownersOwn)).andExpect(status().isOk());
        as(Role.SALES_STAFF, standIn, get(STAFF + "/" + routedToTheCover)).andExpect(status().isOk());

        rows.coverEnded(owner);   // the clock is past the cover's last day

        notFound(as(Role.SALES_STAFF, standIn, get(STAFF + "/" + ownersOwn)));
        // F9 left it with the cover: its agent still reads it while it is open.
        as(Role.SALES_STAFF, standIn, get(STAFF + "/" + routedToTheCover)).andExpect(status().isOk());
        total(as(Role.SALES_STAFF, standIn, get(STAFF).param("customerId", alice.customer().toString())), 1);
        reply(standIn, routedToTheCover, "Em xu ly xong");
        move(standIn, routedToTheCover, "RESOLVED");
        notFound(as(Role.SALES_STAFF, standIn, get(STAFF + "/" + routedToTheCover)));
        as(Role.SALES_STAFF, owner, get(STAFF + "/" + routedToTheCover)).andExpect(status().isOk());
    }

    @Test
    @DisplayName("C-C / A5: after the customer moves from A to B, B reads its history, ended ones included; A gets 404 "
            + "on the moved and the ended ones and lists none")
    void afterAReassignmentTheNewOwnerReadsTheHistoryAndTheFormerOwnerNothing() throws Exception {
        Portal alice = owned(owner);
        UUID ended = open(alice, "Cu");
        reply(owner, ended, "Da xong");
        move(owner, ended, "RESOLVED");
        UUID active = open(alice, "Moi");
        reply(owner, active, "Em nghe a");

        rows.change(alice, otherSales, manager);
        Await.until("the open conversation follows the new owner", ChatScopeRows.WAIT,
                () -> otherSales.equals(rows.agentOf(active)));
        assertThat(rows.agentOf(ended)).as("an ended one stays with its agent").isEqualTo(owner);

        for (UUID conversation : List.of(ended, active)) {
            as(Role.SALES_STAFF, otherSales, get(STAFF + "/" + conversation)).andExpect(status().isOk());
            as(Role.SALES_STAFF, otherSales, get(STAFF + "/" + conversation + "/messages"))
                    .andExpect(status().isOk());
            notFound(as(Role.SALES_STAFF, owner, get(STAFF + "/" + conversation)));
            notFound(as(Role.SALES_STAFF, owner, get(STAFF + "/" + conversation + "/messages")));
        }
        total(as(Role.SALES_STAFF, owner, get(STAFF).param("customerId", alice.customer().toString())
                .param("status", "ACTIVE", "RESOLVED")), 0);
        JsonNode formerBadge = data(as(Role.SALES_STAFF, owner, get("/api/v1/chat/unread-count")));
        JsonNode formerUnread = data(as(Role.SALES_STAFF, owner, get(STAFF).param("mine", "true")
                .param("unread", "true")));
        assertThat(ids(formerUnread)).as("the ended one still assigned to A is not A's news").doesNotContain(ended);
        assertThat(formerUnread.path("totalElements").asLong()).isEqualTo(formerBadge.path("conversations").asLong());
    }

    @Test
    @DisplayName("C-C: a chat supervisor (Sales Manager) and the System Admin read every conversation and list them")
    void aSupervisorAndTheAdministratorReadEveryConversation() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = open(alice, "Can ho tro");

        for (Role role : List.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)) {
            UUID who = role == Role.SALES_MANAGER ? manager : admin;
            as(role, who, get(STAFF + "/" + conversation)).andExpect(status().isOk());
            as(role, who, get(STAFF + "/" + conversation + "/messages")).andExpect(status().isOk());
            total(as(role, who, get(STAFF).param("customerId", alice.customer().toString())), 1);
        }
    }

    @Test
    @DisplayName("C-C / A1: a colleague handed an open conversation reads it - and only it - until it ends")
    void aHandedOverColleagueReadsTheOpenConversationUntilItEnds() throws Exception {
        Portal alice = owned(owner);
        UUID handed = open(alice, "Nho dong nghiep");
        UUID kept = open(alice, "Giu lai");
        as(Role.SALES_STAFF, owner, post(STAFF + "/" + handed + "/assignment").contentType(MediaType.APPLICATION_JSON)
                .content("{\"agentId\":\"" + otherSales + "\",\"note\":\"Em nghi phep\"}")).andExpect(status().isOk());

        as(Role.SALES_STAFF, otherSales, get(STAFF + "/" + handed)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.canReply").value(true));
        notFound(as(Role.SALES_STAFF, otherSales, get(STAFF + "/" + kept)));
        total(as(Role.SALES_STAFF, otherSales, get(STAFF).param("customerId", alice.customer().toString())), 1);
        reply(otherSales, handed, "Em ho tro anh");
        move(otherSales, handed, "RESOLVED");

        notFound(as(Role.SALES_STAFF, otherSales, get(STAFF + "/" + handed)));
        as(Role.SALES_STAFF, owner, get(STAFF + "/" + handed)).andExpect(status().isOk());
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Files (C-2 IDOR)
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("C-2 IDOR: one's own file under another's conversation id, and another's file under one's own "
            + "readable conversation id, are both 404")
    void aFileIsReachedOnlyThroughItsOwnReadableConversation() throws Exception {
        Portal alice = owned(owner);
        Portal bob = owned(otherSales);
        UUID mine = open(alice, "Anh mau");
        UUID theirs = open(bob, "Anh cua toi");
        UUID myFile = rows.attachment(mine, alice.account());
        UUID theirFile = rows.attachment(theirs, bob.account());

        as(Role.SALES_STAFF, owner, get(STAFF + "/" + mine + "/attachments/" + myFile + "/link"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.url").isNotEmpty());
        notFound(as(Role.SALES_STAFF, owner, get(STAFF + "/" + theirs + "/attachments/" + myFile + "/link")));
        as(Role.SALES_STAFF, owner, get(STAFF + "/" + mine + "/attachments/" + theirFile + "/link"))
                .andExpect(status().isNotFound());
        notFound(as(Role.SALES_STAFF, owner, get(STAFF + "/" + theirs + "/attachments/" + theirFile + "/link")));
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Mentions (C-5, A4)
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("C-5 / A4: a note mentioning someone who cannot read the conversation is 409 CHAT_MENTION_NOT_READER "
            + "naming them, and nothing is stored")
    void aMentionOfANonReaderIsRefusedAndNothingIsStored() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = open(alice, "Hoi cong no");
        UUID accountant = rows.staff("ACCOUNTANT");

        String refused = body(as(Role.SALES_STAFF, owner, post(STAFF + "/" + conversation + "/notes")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"Nho xem giup\",\"mentions\":[\"" + manager + "\",\"" + accountant + "\",\""
                        + otherSales + "\"]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CHAT_MENTION_NOT_READER")));
        List<String> named = new ArrayList<>();
        json.readTree(refused).path("details").path("userIds").forEach(id -> named.add(id.asText()));
        assertThat(named).containsExactlyInAnyOrder(accountant.toString(), otherSales.toString());
        assertThat(rows.count("SELECT count(*) FROM chat.message WHERE conversation_id = ? AND kind = 'INTERNAL_NOTE'",
                conversation)).isZero();
        assertThat(rows.count("SELECT count(*) FROM chat.message_mention mm JOIN chat.message m ON m.id ="
                + " mm.message_id WHERE m.conversation_id = ?", conversation)).isZero();
    }

    @Test
    @DisplayName("C-5: a note mentioning readers - a supervisor, a cover in force - is stored with its mentions")
    void aMentionOfReadersIsStored() throws Exception {
        UUID standIn = rows.staff("SALES_STAFF");
        Portal alice = owned(owner);
        UUID conversation = open(alice, "Hoi bao gia");
        rows.cover(owner, standIn);

        as(Role.SALES_STAFF, owner, post(STAFF + "/" + conversation + "/notes").contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"Hai anh xem\",\"mentions\":[\"" + manager + "\",\"" + standIn + "\"]}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.mentions.length()").value(2));
        assertThat(rows.count("SELECT count(*) FROM chat.message_mention mm JOIN chat.message m ON m.id ="
                + " mm.message_id WHERE m.conversation_id = ?", conversation)).isEqualTo(2L);
    }

    @Test
    @DisplayName("C-5: the mention picker for a conversation offers only its readers, and is 404 for a caller who does "
            + "not read it")
    void theMentionPickerOffersOnlyTheConversationsReaders() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = open(alice, "Ai doc duoc");
        String tag = "Zq" + Long.toString(ThreadLocalRandom.current().nextLong(1L << 40), 36);
        UUID accountant = rows.staff("ACCOUNTANT");
        rows.name(manager, "Quan Ly " + tag);
        rows.name(otherSales, "Sale Khac " + tag);
        rows.name(accountant, "Ke Toan " + tag);

        JsonNode everyone = data(as(Role.SALES_STAFF, owner, get("/api/v1/chat/staff").param("q", tag)));
        assertThat(everyone.findValuesAsText("id")).containsExactlyInAnyOrder(manager.toString(),
                otherSales.toString(), accountant.toString());
        JsonNode readers = data(as(Role.SALES_STAFF, owner, get("/api/v1/chat/staff").param("q", tag)
                .param("conversationId", conversation.toString())));
        assertThat(readers.findValuesAsText("id")).containsExactly(manager.toString());
        notFound(as(Role.SALES_STAFF, otherSales, get("/api/v1/chat/staff").param("q", tag)
                .param("conversationId", conversation.toString())));
    }

    // ---- helpers

    private Portal owned(UUID salesOwner) {
        Portal portal = rows.portal();
        rows.own(portal, salesOwner);
        return portal;
    }

    /** A new conversation of the customer, routed as the portal routes one, in which the customer writes. */
    private UUID open(Portal who, String text) throws Exception {
        UUID conversation = rows.openThroughTheRouter(who);
        http.asCustomer(who.account(), post(MINE + "/" + conversation + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"" + text + "\"}"))
                .andExpect(status().isCreated());
        return conversation;
    }

    private UUID firstMessage(UUID conversation) throws Exception {
        return UUID.fromString(data(as(Role.SALES_STAFF, owner, get(STAFF + "/" + conversation + "/messages")))
                .path("items").get(0).path("id").asText());
    }

    private UUID cannedResponse(UUID author) throws Exception {
        return UUID.fromString(data(as(Role.SALES_STAFF, author, post("/api/v1/chat/canned-responses")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Chao\",\"body\":\"Chao {customerName}\"}")).andExpect(status().isCreated()))
                .path("id").asText());
    }

    private long queued(UUID who) throws Exception {
        return data(as(Role.SALES_STAFF, who, get("/api/v1/chat/unread-count"))).path("queued").asLong();
    }

    private void reply(UUID agent, UUID conversation, String text) throws Exception {
        reply(Role.SALES_STAFF, agent, conversation, text);
    }

    private void reply(Role role, UUID agent, UUID conversation, String text) throws Exception {
        as(role, agent, post(STAFF + "/" + conversation + "/messages").contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"" + text + "\"}")).andExpect(status().isCreated());
    }

    private void move(UUID agent, UUID conversation, String target) throws Exception {
        move(Role.SALES_STAFF, agent, conversation, target);
    }

    private void move(Role role, UUID agent, UUID conversation, String target) throws Exception {
        as(role, agent, post(STAFF + "/" + conversation + "/status").contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"" + target + "\"}")).andExpect(status().isOk());
    }

    private ResultActions as(Role role, UUID user, MockHttpServletRequestBuilder request) throws Exception {
        return http.asRole(role, user, request);
    }

    private static ResultActions notFound(ResultActions result) throws Exception {
        return result.andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value(NOT_FOUND));
    }

    private void total(ResultActions result, long expected) throws Exception {
        result.andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(expected));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(body(result.andExpect(status().is2xxSuccessful()))).path("data");
    }

    private static List<UUID> ids(JsonNode page) {
        List<UUID> ids = new ArrayList<>();
        page.path("items").forEach(item -> ids.add(UUID.fromString(item.path("id").asText())));
        return ids;
    }

    private static String body(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
