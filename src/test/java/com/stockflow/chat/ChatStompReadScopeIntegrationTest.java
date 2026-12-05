package com.stockflow.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.chat.ChatScopeRows.Portal;
import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.service.ConversationWriter;
import com.stockflow.chat.internal.service.SocketRevocations;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.common.websocket.StaffSocketSessions;
import com.stockflow.contracts.SalesOwnerChangeReason;
import com.stockflow.customer.api.AssignSalesOwnerCommand;
import com.stockflow.customer.api.SalesOwnership;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.internal.service.StaffCoverService;
import com.stockflow.support.Await;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.TestTokens;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketExtension;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The chat's socket keeps to who reads (role screens §C-6, §C-7 as the lead extended it; QUYET-DINH A1, A3, A4, A5), on
 * a real port: the staff queue topic says only that a conversation changed, its full row goes to the user queues of
 * those who read it as theirs - worked out after the commit; a salesperson who may not read a conversation cannot
 * subscribe to its topics nor signal typing in it; and whenever the access narrows - a customer changes hands or gets
 * its first owner, a conversation is handed back or ends, a cover ends or is cancelled - every socket following a
 * conversation its user no longer reads is closed (4001) and nothing more reaches it, while the others stay; a socket
 * ends at its token's expiry (4002); a mentioned reader is pushed the note.
 *
 * <h2>No fixed waits (review finding T-6)</h2>
 *
 * <p>A subscription is known to have landed when a probe published to it after the SUBSCRIBE arrives ({@link #live}).
 * "Nothing leaked" is asserted only once a probe published <i>after</i> the action has arrived on the same socket
 * ({@link #quiet}): the broker keeps one socket's frames in publication order
 * ({@code WebSocketConfig}: {@code setPreservePublishOrder}), so anything the action sent that socket came before it. A
 * socket the server closed receives nothing after its close. Probes are left out of what the assertions look at.</p>
 *
 * <p>The context of {@link ChatStompIntegrationTest} (a real port, the secured test properties, only token decoding
 * stubbed), so the two share it.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000"})
class ChatStompReadScopeIntegrationTest {

    private static final long WAIT_SECONDS = 20;
    private static final String MINE = "/api/v1/chat/me/conversations";
    private static final String STAFF = "/api/v1/chat/conversations";
    private static final String INBOX = "/topic/chat.inbox";
    private static final String USER_QUEUE = "/user/queue/chat";
    private static final String PROBE = "test.probe";

    @LocalServerPort int port;
    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired ApplicationContext context;
    @Autowired SimpMessagingTemplate messaging;
    @Autowired SocketRevocations revocations;
    @Autowired JdbcTemplate jdbc;
    @Autowired StaffSocketSessions registry;

    private final List<StompSession> sessions = new ArrayList<>();
    private SecuredMvc http;
    private ChatScopeRows rows;
    private UUID owner;
    private UUID otherSales;
    private UUID manager;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        rows = new ChatScopeRows(context);
        owner = rows.staff("SALES_STAFF");
        otherSales = rows.staff("SALES_STAFF");
        manager = rows.staff("SALES_MANAGER");
    }

    @AfterEach
    void disconnect() {
        sessions.forEach(session -> {
            if (session.isConnected()) {
                session.disconnect();
            }
        });
    }

    @Test
    @DisplayName("C-6 / A5: /topic/chat.inbox frames carry data == null; the full row reaches the owner's user queue "
            + "and never another salesperson's")
    void theInboxTopicCarriesNoConversationData() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = rows.openThroughTheRouter(alice);
        Socket owners = connect(owner, Role.SALES_STAFF);
        Frames ownersInbox = live(owners, INBOX);
        Frames ownersQueue = live(owners, USER_QUEUE);
        Socket others = connect(otherSales, Role.SALES_STAFF);
        Frames othersInbox = live(others, INBOX);
        Frames othersQueue = live(others, USER_QUEUE);

        String text = "Noi dung rieng " + UUID.randomUUID();
        customerWrites(alice, conversation, text);

        JsonNode row = ownersQueue.await(frame -> conversation.toString().equals(frame.path("conversationId").asText())
                && text.equals(frame.path("data").path("lastMessage").path("body").asText(null)));
        assertThat(row.path("type").asText()).isEqualTo("conversation.updated");
        JsonNode ping = othersInbox.await(frame -> conversation.toString().equals(frame.path("conversationId")
                .asText()));
        assertThat(ping.path("type").asText()).isEqualTo("conversation.updated");
        assertThat(ping.has("data")).as("the field is there, and empty").isTrue();
        assertThat(ping.path("data").isNull()).isTrue();
        ownersInbox.await(frame -> conversation.toString().equals(frame.path("conversationId").asText()));
        quiet(owners, ownersInbox, INBOX);
        quiet(others, othersInbox, INBOX);
        quiet(others, othersQueue, USER_QUEUE);
        assertThat(ownersInbox.all()).allMatch(frame -> frame.path("data").isNull());
        assertThat(othersInbox.all()).allMatch(frame -> frame.path("data").isNull());
        assertThat(othersQueue.all()).noneMatch(frame -> frame.toString().contains(conversation.toString()));
        assertThat(others.all()).noneMatch(frame -> frame.toString().contains(text));
    }

    @Test
    @DisplayName("C-6: another salesperson's SUBSCRIBE to the conversation's topic and to its staff topic is refused; "
            + "the owner's and a supervisor's are not")
    void aForeignSubscriptionIsRefused() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = rows.openThroughTheRouter(alice);

        assertThat(refused(otherSales, Role.SALES_STAFF, topic(conversation))).as("the conversation's topic").isTrue();
        assertThat(refused(otherSales, Role.SALES_STAFF, staffTopic(conversation))).as("its staff topic").isTrue();
        assertThat(refused(owner, Role.SALES_STAFF, staffTopic(conversation))).as("the owner").isFalse();
        assertThat(refused(manager, Role.SALES_MANAGER, staffTopic(conversation))).as("a chat supervisor").isFalse();
    }

    @Test
    @DisplayName("C-6: another salesperson's typing SEND into the conversation is refused, and nobody sees it")
    void aForeignTypingSignalIsRefused() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = rows.openThroughTheRouter(alice);
        Socket owners = connect(owner, Role.SALES_STAFF);
        Frames topic = live(owners, topic(conversation));
        Socket others = connect(otherSales, Role.SALES_STAFF);

        others.session.send("/app/chat.conversations." + conversation + ".typing", Map.of("typing", true));

        assertThat(others.awaitRefusal()).isTrue();
        quiet(owners, topic, topic(conversation));
        assertThat(topic.all()).noneMatch(frame -> "typing".equals(frame.path("type").asText()));
    }

    @Test
    @DisplayName("C-7 / A5: reassignment A->B closes A's socket with 4001 access-changed; A's re-SUBSCRIBE to the moved "
            + "and to the ended conversation is refused; B subscribes to the history")
    void aReassignmentClosesTheFormerOwnersSocketAndRefusesItsResubscription() throws Exception {
        Portal alice = owned(owner);
        UUID ended = rows.openThroughTheRouter(alice);
        reply(owner, ended, "Da xong");
        move(owner, ended, "RESOLVED");
        UUID active = rows.openThroughTheRouter(alice);
        Socket former = connect(owner, Role.SALES_STAFF);
        live(former, topic(active));

        rows.change(alice, otherSales, manager);

        assertThat(former.awaitClose().getCode()).isEqualTo(StaffSocketSessions.ACCESS_CHANGED.getCode());
        Await.until("the open conversation follows the new owner", ChatScopeRows.WAIT,
                () -> otherSales.equals(rows.agentOf(active)));
        assertThat(refused(owner, Role.SALES_STAFF, topic(active))).as("the moved conversation").isTrue();
        assertThat(refused(owner, Role.SALES_STAFF, staffTopic(ended))).as("the ended one, still assigned to A")
                .isTrue();
        assertThat(refused(otherSales, Role.SALES_STAFF, staffTopic(ended))).as("B reads the history").isFalse();
    }

    @Test
    @DisplayName("C-7: after a reassignment mid-subscription, no frame of the conversation reaches the former owner; "
            + "the new owner receives them")
    void framesStopReachingTheFormerOwnerAfterAReassignment() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = rows.openThroughTheRouter(alice);
        Socket former = connect(owner, Role.SALES_STAFF);
        Frames formerTopic = live(former, topic(conversation));
        customerWrites(alice, conversation, "Truoc khi chuyen");
        formerTopic.await(frame -> "Truoc khi chuyen".equals(frame.path("data").path("body").asText(null)));

        rows.change(alice, otherSales, manager);
        former.awaitClose();
        Await.until("the conversation follows the new owner", ChatScopeRows.WAIT,
                () -> otherSales.equals(rows.agentOf(conversation)));
        Socket next = connect(otherSales, Role.SALES_STAFF);
        Frames nextTopic = live(next, topic(conversation));
        customerWrites(alice, conversation, "Sau khi chuyen");

        nextTopic.await(frame -> "Sau khi chuyen".equals(frame.path("data").path("body").asText(null)));
        assertThat(former.all()).as("closed before the message").noneMatch(frame -> frame.toString()
                .contains("Sau khi chuyen"));
    }

    @Test
    @DisplayName("BLOCKER-2 / T-1 / BN-2: a salesperson following a conversation of a customer nobody owned loses the "
            + "socket (4001) the moment the customer gets an owner; the new owner keeps following it")
    void aSubscriptionMadeWhileTheCustomerHadNoOwnerIsCutWhenItGetsOne() throws Exception {
        Portal bob = rows.portal();
        UUID queued = rows.openThroughTheRouter(bob);
        assertThat(rows.statusOf(queued)).isEqualTo("QUEUED");
        Socket others = connect(otherSales, Role.SALES_STAFF);
        live(others, topic(queued));
        live(others, staffTopic(queued));
        Socket owners = connect(owner, Role.SALES_STAFF);
        Frames ownersStaff = live(owners, staffTopic(queued));

        rows.own(bob, owner);

        assertThat(others.awaitClose().getCode()).isEqualTo(StaffSocketSessions.ACCESS_CHANGED.getCode());
        String note = "Chi chu moi doc " + UUID.randomUUID();
        note(owner, queued, note);
        ownersStaff.await(frame -> note.equals(frame.path("data").path("body").asText(null)));
        assertThat(others.all()).noneMatch(frame -> frame.toString().contains(note));
        assertThat(refused(otherSales, Role.SALES_STAFF, staffTopic(queued))).isTrue();
    }

    @Test
    @DisplayName("BLOCKER-2: a salesperson following a queued conversation of an unowned customer loses the socket "
            + "when a colleague claims it and becomes the owner")
    void aSubscriptionMadeWhileUnownedIsCutWhenAColleagueClaimsTheConversation() throws Exception {
        Portal bob = rows.portal();
        UUID queued = rows.openThroughTheRouter(bob);
        Socket others = connect(otherSales, Role.SALES_STAFF);
        live(others, staffTopic(queued));

        http.asRole(Role.SALES_STAFF, owner, post(STAFF + "/" + queued + "/claim")).andExpect(status().isOk());

        assertThat(others.awaitClose().getCode()).isEqualTo(StaffSocketSessions.ACCESS_CHANGED.getCode());
        assertThat(refused(otherSales, Role.SALES_STAFF, staffTopic(queued))).isTrue();
        assertThat(refused(owner, Role.SALES_STAFF, staffTopic(queued))).isFalse();
    }

    @Test
    @DisplayName("MAJOR-1: a colleague who hands the conversation back loses its subscription (4001) and receives no "
            + "later internal note; the owner keeps it")
    void aColleagueWhoHandsTheConversationBackLosesItsSubscription() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = rows.openThroughTheRouter(alice);
        hand(owner, conversation, otherSales);
        Socket colleague = connect(otherSales, Role.SALES_STAFF);
        live(colleague, staffTopic(conversation));
        Socket owners = connect(owner, Role.SALES_STAFF);
        Frames ownersStaff = live(owners, staffTopic(conversation));

        hand(otherSales, conversation, owner);

        assertThat(colleague.awaitClose().getCode()).isEqualTo(StaffSocketSessions.ACCESS_CHANGED.getCode());
        String note = "Sau khi tra lai " + UUID.randomUUID();
        note(owner, conversation, note);
        ownersStaff.await(frame -> note.equals(frame.path("data").path("body").asText(null)));
        assertThat(colleague.all()).noneMatch(frame -> frame.toString().contains(note));
    }

    @Test
    @DisplayName("MAJOR-1 / A1: a colleague whose handed conversation ends loses its subscription (4001); the owner, "
            + "who reads the history, keeps it")
    void aColleagueWhoseHandedConversationEndsLosesItsSubscription() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = rows.openThroughTheRouter(alice);
        hand(owner, conversation, otherSales);
        Socket colleague = connect(otherSales, Role.SALES_STAFF);
        live(colleague, staffTopic(conversation));
        Socket owners = connect(owner, Role.SALES_STAFF);
        Frames ownersStaff = live(owners, staffTopic(conversation));

        reply(otherSales, conversation, "Em xu ly xong");
        move(otherSales, conversation, "RESOLVED");

        assertThat(colleague.awaitClose().getCode()).isEqualTo(StaffSocketSessions.ACCESS_CHANGED.getCode());
        quiet(owners, ownersStaff, staffTopic(conversation));
        assertThat(owners.closed()).as("the owner still reads it").isFalse();
    }

    @Test
    @DisplayName("BLOCKER-2 / MAJOR-1: a cover that ended keeps no subscription into the next business day - the "
            + "rollover judges every live one again; the open conversation still assigned to the stand-in stays")
    void aCoverThatEndedKeepsNoSubscriptionIntoTheNextDay() throws Exception {
        UUID standIn = rows.staff("SALES_STAFF");
        Portal alice = owned(owner);
        UUID ownersOwn = rows.openThroughTheRouter(alice);
        rows.cover(owner, standIn);
        UUID routedToTheCover = rows.openThroughTheRouter(alice);
        assertThat(rows.agentOf(routedToTheCover)).isEqualTo(standIn);
        Socket onTheOwners = connect(standIn, Role.SALES_STAFF);
        live(onTheOwners, staffTopic(ownersOwn));
        Socket onItsOwn = connect(standIn, Role.SALES_STAFF);
        Frames own = live(onItsOwn, staffTopic(routedToTheCover));

        rows.coverEnded(owner);   // the clock is past the cover's last day
        revocations.atDayRollover();

        assertThat(onTheOwners.awaitClose().getCode()).isEqualTo(StaffSocketSessions.ACCESS_CHANGED.getCode());
        quiet(onItsOwn, own, staffTopic(routedToTheCover));
        assertThat(onItsOwn.closed()).as("F9: its open assigned conversation is still its to read").isFalse();
    }

    @Test
    @DisplayName("C-7: a cover cancelled by hand takes the stand-in's subscriptions to the absent owner's customers at "
            + "once (4001)")
    void aCoverCancelledByHandLosesItsSubscriptionAtOnce() throws Exception {
        UUID standIn = rows.staff("SALES_STAFF");
        Portal alice = owned(owner);
        UUID ownersOwn = rows.openThroughTheRouter(alice);
        rows.cover(owner, standIn);
        Socket cover = connect(standIn, Role.SALES_STAFF);
        live(cover, staffTopic(ownersOwn));
        UUID coverId = jdbc.queryForObject("SELECT id FROM identity.staff_cover WHERE user_id = ? AND status = 'ACTIVE'",
                UUID.class, owner);

        context.getBean(StaffCoverService.class).cancel(coverId, owner, false);

        assertThat(cover.awaitClose().getCode()).isEqualTo(StaffSocketSessions.ACCESS_CHANGED.getCode());
    }

    @Test
    @DisplayName("T-4: moving a salesperson's customers one after the other closes their socket once, for the "
            + "conversation it followed; the socket they reconnect with, following none of the moved ones, stays")
    void aBulkTransferDoesNotCloseAReconnectedSocketAgain() throws Exception {
        Portal first = owned(owner);
        Portal second = owned(owner);
        Portal kept = owned(owner);
        UUID firsts = rows.openThroughTheRouter(first);
        rows.openThroughTheRouter(second);
        UUID keptOne = rows.openThroughTheRouter(kept);
        Socket before = connect(owner, Role.SALES_STAFF);
        live(before, staffTopic(firsts));

        rows.change(first, otherSales, manager);
        assertThat(before.awaitClose().getCode()).isEqualTo(StaffSocketSessions.ACCESS_CHANGED.getCode());
        // As the back office reconnects: the queue, its own queue, and the conversations it still reads.
        Socket reconnected = connect(owner, Role.SALES_STAFF);
        live(reconnected, INBOX);
        Frames queue = live(reconnected, USER_QUEUE);
        live(reconnected, staffTopic(keptOne));

        rows.change(second, otherSales, manager);
        Await.until("every listener of the second move ran", ChatScopeRows.WAIT,
                () -> pendingOwnerChangesOf(second.customer()) == 0);

        quiet(reconnected, queue, USER_QUEUE);
        assertThat(reconnected.closed()).as("it follows nothing of the second customer").isFalse();
    }

    @Test
    @DisplayName("T-3: a conversation's row committed just after its customer moved is pushed to the new owner, never "
            + "to the former one - its readers are worked out after the commit")
    void aRowCommittedJustAfterAnOwnerChangeIsNotPushedToTheFormerOwner() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = rows.openThroughTheRouter(alice);
        hand(owner, conversation, otherSales);   // its agent reads it whoever owns the customer
        UUID next = rows.staff("SALES_STAFF");
        Socket formers = connect(owner, Role.SALES_STAFF);
        Frames formerQueue = live(formers, USER_QUEUE);
        Socket nexts = connect(next, Role.SALES_STAFF);
        Frames nextQueue = live(nexts, USER_QUEUE);
        String text = "Ngay sau khi chuyen " + UUID.randomUUID();
        SalesOwnership ownership = context.getBean(SalesOwnership.class);
        ConversationWriter writer = context.getBean(ConversationWriter.class);
        PlatformTransactionManager transactions = context.getBean(PlatformTransactionManager.class);
        TransactionTemplate message = new TransactionTemplate(transactions);
        TransactionTemplate change = new TransactionTemplate(transactions);
        change.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        long version = ownership.ownerOf(alice.customer()).orElseThrow().version();

        // The customer's message is written; then the customer moves, and that commits; then the message commits.
        message.executeWithoutResult(outer -> {
            Conversation c = writer.lock(conversation);
            Actor customer = Actor.customer(alice.account());
            Instant now = writer.now();
            writer.post(c, customer, null, text, it -> it.acceptCustomerMessage(customer, now, writer.due(now)),
                    seq -> ChatMessage.text(Identifiers.newId(), c.id(), seq, customer, text, null, null, now));
            change.executeWithoutResult(inner -> ownership.assign(new AssignSalesOwnerCommand(alice.customer(), next,
                    SalesOwnerChangeReason.WORKLOAD, "race test", false, version, manager)));
        });

        nextQueue.await(frame -> conversation.toString().equals(frame.path("conversationId").asText())
                && text.equals(frame.path("data").path("lastMessage").path("body").asText(null)));
        quiet(formers, formerQueue, USER_QUEUE);
        assertThat(formerQueue.all()).noneMatch(frame -> frame.toString().contains(text));
    }

    @Test
    @DisplayName("N-1: a SUBSCRIBE reusing a live subscription id - the topic of a conversation, then the user queue "
            + "under the same id - is refused and the socket cut, so no subscription hides from the recheck and no "
            + "later note of the conversation reaches it")
    void aReusedSubscriptionIdIsRefusedAndTheSocketCut() throws Exception {
        Portal bob = rows.portal();
        UUID queued = rows.openThroughTheRouter(bob);
        Socket others = connect(otherSales, Role.SALES_STAFF);
        live(others, staffTopic(queued), "dup");
        Socket owners = connect(owner, Role.SALES_STAFF);
        Frames ownersStaff = live(owners, staffTopic(queued));

        others.subscribe(USER_QUEUE, "dup");

        assertThat(others.awaitRefusal()).as("the reused id is refused").isTrue();
        others.awaitClose();
        rows.own(bob, owner);
        String note = "Sau id trung " + UUID.randomUUID();
        note(owner, queued, note);
        ownersStaff.await(frame -> note.equals(frame.path("data").path("body").asText(null)));
        assertThat(others.all()).noneMatch(frame -> frame.toString().contains(note));
    }

    @Test
    @DisplayName("R2-1: subscribing to a conversation and leaving it more times than a socket may keep subscriptions "
            + "leaves the socket up, and the registry holds what it still follows")
    void subscribeUnsubscribeCyclesKeepTheRegistryBounded() throws Exception {
        Portal bob = rows.portal();
        UUID queued = rows.openThroughTheRouter(bob);
        Socket others = connect(otherSales, Role.SALES_STAFF);
        Frames queue = live(others, USER_QUEUE);

        for (int i = 0; i < StaffSocketSessions.MAX_SUBSCRIPTIONS + 20; i++) {
            live(others, staffTopic(queued)).unsubscribe();
        }

        // Each UNSUBSCRIBE came after its SUBSCRIBE was live, so the registry lets it go; at most a straggler or two
        // whose UNSUBSCRIBE overtook the last handler of its SUBSCRIBE may stay, as the registry must keep those.
        Await.until("the registry forgets the topic the socket left", ChatScopeRows.WAIT,
                () -> kept(otherSales).size() <= 3);
        quiet(others, queue, USER_QUEUE);
        assertThat(others.closed()).as("never past the cap").isFalse();
        assertThat(kept(otherSales)).contains(USER_QUEUE);
    }

    @Test
    @DisplayName("R2-1: a salesperson who left a conversation's topic keeps the socket when its customer gets an owner; "
            + "one still following it loses it")
    void aNarrowingDoesNotCloseASocketForATopicItLeft() throws Exception {
        Portal bob = rows.portal();
        UUID queued = rows.openThroughTheRouter(bob);
        Socket left = connect(otherSales, Role.SALES_STAFF);
        Frames queue = live(left, USER_QUEUE);
        live(left, staffTopic(queued)).unsubscribe();
        Await.until("the registry forgets the topic the socket left", ChatScopeRows.WAIT,
                () -> !kept(otherSales).contains(staffTopic(queued)));
        Socket following = connect(rows.staff("SALES_STAFF"), Role.SALES_STAFF);
        live(following, staffTopic(queued));

        rows.own(bob, owner);

        assertThat(following.awaitClose().getCode()).isEqualTo(StaffSocketSessions.ACCESS_CHANGED.getCode());
        quiet(left, queue, USER_QUEUE);
        assertThat(left.closed()).as("judged for nothing it still follows").isFalse();
    }

    /** The destinations the registry keeps for the sockets of {@code user}. */
    private List<String> kept(UUID user) {
        return registry.subscriptionsWhere(subscription -> user.toString().equals(subscription.principal().getName()))
                .stream().map(StaffSocketSessions.Subscription::destination).toList();
    }

    @Test
    @DisplayName("N-3: a logout closes the sockets of that sign-in session (4001) - their subscriptions are judged "
            + "again and the session is no longer live; a socket of the account's other session stays")
    void aLogoutClosesTheSocketsOfThatSessionOnly() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = rows.openThroughTheRouter(alice);
        UUID signedOut = session(owner);
        UUID kept = session(owner);
        Socket leaving = connect(owner, TestTokens.bearer(decoder, owner, Map.of("sid", signedOut.toString()),
                Role.SALES_STAFF.authority()));
        live(leaving, staffTopic(conversation));
        Socket staying = connect(owner, TestTokens.bearer(decoder, owner, Map.of("sid", kept.toString()),
                Role.SALES_STAFF.authority()));
        Frames stays = live(staying, staffTopic(conversation));

        context.getBean(IdentityService.class).logout(owner, signedOut);

        assertThat(leaving.awaitClose().getCode()).isEqualTo(StaffSocketSessions.ACCESS_CHANGED.getCode());
        quiet(staying, stays, staffTopic(conversation));
        assertThat(staying.closed()).as("the other session is still live").isFalse();
    }

    @Test
    @DisplayName("C-7: a socket is closed at its token's expiry with 4002 token-expired")
    void aSocketIsClosedAtItsTokensExpiry() throws Exception {
        Instant expiry = Instant.now().plusSeconds(3);
        Socket socket = connect(owner, TestTokens.bearer(decoder, owner, Map.of(JwtClaimNames.EXP, expiry),
                Role.SALES_STAFF.authority()));
        socket.subscribe(INBOX);

        CloseStatus closed = socket.awaitClose();

        assertThat(closed.getCode()).isEqualTo(StaffSocketSessions.TOKEN_EXPIRED.getCode());
        assertThat(Instant.now()).isAfterOrEqualTo(expiry.minusMillis(500));
    }

    @Test
    @DisplayName("C-5 / C-6: a mentioned reader is pushed the note on their own queue")
    void aMentionedReaderIsPushedTheNote() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = rows.openThroughTheRouter(alice);
        Socket managers = connect(manager, Role.SALES_MANAGER);
        Frames queue = live(managers, USER_QUEUE);

        String note = "Anh xem giup " + UUID.randomUUID();
        http.asRole(Role.SALES_STAFF, owner, post(STAFF + "/" + conversation + "/notes")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"" + note + "\",\"mentions\":[\"" + manager + "\"]}"))
                .andExpect(status().isCreated());

        JsonNode pushed = queue.await(frame -> note.equals(frame.path("data").path("body").asText(null)));
        assertThat(pushed.path("data").path("kind").asText()).isEqualTo("INTERNAL_NOTE");
    }

    @Test
    @DisplayName("SORT-COL-0303: a row pushed to the owner's queue carries the key the inbox is ordered by, as stored, "
            + "and it moves forward with every change")
    void aPushedRowCarriesTheSortKeyOfTheInbox() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = rows.openThroughTheRouter(alice);
        Socket owners = connect(owner, Role.SALES_STAFF);
        Frames queue = live(owners, USER_QUEUE);

        String text = "Tin moi " + UUID.randomUUID();
        customerWrites(alice, conversation, text);
        // A message is several writes of the row in one request; the last frame carries the key the database holds.
        quiet(owners, queue, USER_QUEUE);
        Instant stored = storedKey(conversation);
        JsonNode message = queue.await(frame -> conversation.toString().equals(frame.path("conversationId").asText())
                && text.equals(frame.path("data").path("lastMessage").path("body").asText(null))
                && stored.equals(Instant.parse(frame.path("data").path("modifiedOrCreatedAt").asText("1970-01-01T00:00:00Z"))));
        Instant afterMessage = Instant.parse(message.path("data").path("modifiedOrCreatedAt").asText());
        // A change that is no message - a status move - carries a newer key, again the one the database holds.
        reply(owner, conversation, "Em da nhan");
        move(owner, conversation, "RESOLVED");
        quiet(owners, queue, USER_QUEUE);
        Instant storedAfterMove = storedKey(conversation);
        JsonNode moved = queue.await(frame -> conversation.toString().equals(frame.path("conversationId").asText())
                && "RESOLVED".equals(frame.path("data").path("status").asText(null))
                && storedAfterMove.equals(Instant.parse(
                        frame.path("data").path("modifiedOrCreatedAt").asText("1970-01-01T00:00:00Z"))));
        Instant afterMove = Instant.parse(moved.path("data").path("modifiedOrCreatedAt").asText());
        assertThat(afterMove).isAfter(afterMessage).isEqualTo(storedKey(conversation));
    }

    private Instant storedKey(UUID conversation) {
        return jdbc.queryForObject("SELECT coalesce(last_modified_at, created_at) FROM chat.conversation WHERE id = ?",
                java.sql.Timestamp.class, conversation).toInstant();
    }

    // ---- helpers

    private Portal owned(UUID salesOwner) {
        Portal portal = rows.portal();
        rows.own(portal, salesOwner);
        return portal;
    }

    private static String topic(UUID conversation) {
        return "/topic/chat.conversations." + conversation;
    }

    private static String staffTopic(UUID conversation) {
        return topic(conversation) + ".staff";
    }

    private void customerWrites(Portal who, UUID conversation, String text) throws Exception {
        http.asCustomer(who.account(), post(MINE + "/" + conversation + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"" + text + "\"}"))
                .andExpect(status().isCreated());
    }

    private void reply(UUID agent, UUID conversation, String text) throws Exception {
        http.asRole(Role.SALES_STAFF, agent, post(STAFF + "/" + conversation + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"" + text + "\"}"))
                .andExpect(status().isCreated());
    }

    private void note(UUID author, UUID conversation, String text) throws Exception {
        http.asRole(Role.SALES_STAFF, author, post(STAFF + "/" + conversation + "/notes")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"" + text + "\"}"))
                .andExpect(status().isCreated());
    }

    private void move(UUID agent, UUID conversation, String target) throws Exception {
        http.asRole(Role.SALES_STAFF, agent, post(STAFF + "/" + conversation + "/status")
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"" + target + "\"}"))
                .andExpect(status().isOk());
    }

    private void hand(UUID from, UUID conversation, UUID to) throws Exception {
        http.asRole(Role.SALES_STAFF, from, post(STAFF + "/" + conversation + "/assignment")
                .contentType(MediaType.APPLICATION_JSON).content("{\"agentId\":\"" + to + "\"}"))
                .andExpect(status().isOk());
    }

    /** The owner changes of the customer some listener has not finished with yet. */
    private long pendingOwnerChangesOf(UUID customer) {
        return jdbc.queryForObject("SELECT count(*) FROM event_publication WHERE completion_date IS NULL"
                + " AND event_type LIKE '%CustomerSalesOwnerChanged' AND serialized_event LIKE ?", Long.class,
                "%" + customer + "%");
    }

    /**
     * Whether a fresh socket of {@code user} is refused the subscription: an ERROR frame (the socket then closes), or
     * - not refused - a probe published to the destination arrives on it. No fixed wait either way.
     */
    private boolean refused(UUID user, Role role, String destination) throws Exception {
        Socket socket = connect(user, role);
        Frames frames = socket.subscribe(destination);
        String id = UUID.randomUUID().toString();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (System.nanoTime() < until) {
            if (socket.refusedYet()) {
                return true;
            }
            publish(socket, destination, id);
            if (frames.probed(id, 100)) {
                return false;
            }
        }
        throw new AssertionError("the SUBSCRIBE to " + destination + " was neither refused nor served");
    }

    /** Subscribes, and returns once the subscription is served: a probe published to it after the SUBSCRIBE arrived. */
    private Frames live(Socket socket, String destination) throws InterruptedException {
        return live(socket, destination, null);
    }

    /** {@link #live(Socket, String)} under the subscription id {@code id}; the client's own when null. */
    private Frames live(Socket socket, String destination, String id) throws InterruptedException {
        Frames frames = socket.subscribe(destination, id);
        String probeId = UUID.randomUUID().toString();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (System.nanoTime() < until) {
            publish(socket, destination, probeId);
            if (frames.probed(probeId, 100)) {
                return frames;
            }
        }
        throw new AssertionError("the subscription to " + destination + " never became live");
    }

    /** An active sign-in session of {@code user}, as signing in stores one; its id is a token's {@code sid}. */
    private UUID session(UUID user) {
        UUID id = UUID.randomUUID();
        context.getBean(TransactionTemplate.class).executeWithoutResult(status -> jdbc.update(
                "INSERT INTO identity.user_session (id, user_id, issued_at, expires_at, version, created_at)"
                        + " VALUES (?, ?, NOW(), NOW() + INTERVAL '1 hour', 0, NOW())", id, user));
        return id;
    }

    /**
     * Returns once a probe published now has reached the subscription: whatever was published to this socket before
     * - by the action under test - has arrived before it (one socket's frames keep their publication order).
     */
    private void quiet(Socket socket, Frames frames, String destination) throws InterruptedException {
        String id = UUID.randomUUID().toString();
        publish(socket, destination, id);
        if (!frames.probed(id, TimeUnit.SECONDS.toMillis(WAIT_SECONDS))) {
            throw new AssertionError("the probe to " + destination + " never arrived");
        }
    }

    private void publish(Socket socket, String destination, String id) {
        Map<String, Object> probe = Map.of("type", PROBE, "probe", id);
        if (destination.startsWith("/user/")) {
            messaging.convertAndSendToUser(socket.user.toString(), destination.substring("/user".length()), probe);
        } else {
            messaging.convertAndSend(destination, probe);
        }
    }

    private Socket connect(UUID user, Role role) throws Exception {
        return connect(user, TestTokens.bearer(decoder, user, role));
    }

    private Socket connect(UUID user, String bearer) throws Exception {
        ClosingClient transport = new ClosingClient();
        WebSocketStompClient client = new WebSocketStompClient(transport);
        MappingJackson2MessageConverter converter = new MappingJackson2MessageConverter();
        converter.setObjectMapper(json);
        client.setMessageConverter(converter);
        Socket socket = new Socket(user, transport);
        StompHeaders headers = new StompHeaders();
        headers.add("Authorization", bearer);
        socket.session = client.connectAsync("ws://localhost:" + port + "/ws", new WebSocketHttpHeaders(), headers,
                socket).get(WAIT_SECONDS, TimeUnit.SECONDS);
        sessions.add(socket.session);
        return socket;
    }

    private static boolean isProbe(JsonNode frame) {
        return PROBE.equals(frame.path("type").asText());
    }

    /** A WebSocket client that remembers how the server closed the socket: STOMP's handler never sees the code. */
    private static final class ClosingClient extends StandardWebSocketClient {

        private final CompletableFuture<CloseStatus> closed = new CompletableFuture<>();

        @Override
        protected CompletableFuture<WebSocketSession> executeInternal(WebSocketHandler handler, HttpHeaders headers,
                                                                      URI uri, List<String> protocols,
                                                                      List<WebSocketExtension> extensions,
                                                                      Map<String, Object> attributes) {
            return super.executeInternal(new WebSocketHandlerDecorator(handler) {
                @Override
                public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
                    closed.complete(status);
                    super.afterConnectionClosed(session, status);
                }
            }, headers, uri, protocols, extensions, attributes);
        }
    }

    /** One socket: every frame it received (probes aside), whether the server refused it something, how it closed. */
    private final class Socket extends StompSessionHandlerAdapter {

        private final UUID user;
        private final ClosingClient transport;
        private final List<JsonNode> seen = new CopyOnWriteArrayList<>();
        private final CompletableFuture<Boolean> refused = new CompletableFuture<>();
        private StompSession session;

        Socket(UUID user, ClosingClient transport) {
            this.user = user;
            this.transport = transport;
        }

        Frames subscribe(String destination) {
            return subscribe(destination, null);
        }

        /** Subscribes under the subscription id {@code id}; the client picks one when null. */
        Frames subscribe(String destination, String id) {
            Frames frames = new Frames(seen);
            StompHeaders headers = new StompHeaders();
            headers.setDestination(destination);
            if (id != null) {
                headers.setId(id);
            }
            frames.subscription = session.subscribe(headers, frames);
            return frames;
        }

        @Override
        public void handleException(StompSession failed, StompCommand command, StompHeaders headers, byte[] payload,
                                    Throwable exception) {
            refused.complete(true);
        }

        @Override
        public void handleTransportError(StompSession failed, Throwable exception) {
            refused.complete(true);
        }

        @Override
        public void handleFrame(StompHeaders headers, Object payload) {
            refused.complete(true);   // an ERROR frame
        }

        @Override
        public Type getPayloadType(StompHeaders headers) {
            return byte[].class;
        }

        boolean refusedYet() {
            return refused.isDone() || transport.closed.isDone();
        }

        boolean awaitRefusal() {
            try {
                return refused.get(WAIT_SECONDS, TimeUnit.SECONDS) || transport.closed.isDone();
            } catch (Exception none) {
                return transport.closed.isDone();
            }
        }

        CloseStatus awaitClose() throws Exception {
            return transport.closed.get(WAIT_SECONDS, TimeUnit.SECONDS);
        }

        boolean closed() {
            return transport.closed.isDone();
        }

        List<JsonNode> all() {
            return seen.stream().filter(frame -> !isProbe(frame)).toList();
        }
    }

    /** The frames of one subscription. */
    private static final class Frames implements StompFrameHandler {

        private final List<JsonNode> mine = new CopyOnWriteArrayList<>();
        private final List<JsonNode> socket;
        private StompSession.Subscription subscription;

        Frames(List<JsonNode> socket) {
            this.socket = socket;
        }

        @Override
        public Type getPayloadType(StompHeaders headers) {
            return JsonNode.class;
        }

        @Override
        public void handleFrame(StompHeaders headers, Object payload) {
            if (payload instanceof JsonNode node) {
                mine.add(node);
                socket.add(node);
            }
        }

        /** The first frame (probes aside) {@code wanted} accepts, as soon as it has arrived. */
        JsonNode await(Predicate<JsonNode> wanted) throws InterruptedException {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
            while (System.nanoTime() < until) {
                for (JsonNode frame : mine) {
                    if (!isProbe(frame) && wanted.test(frame)) {
                        return frame;
                    }
                }
                TimeUnit.MILLISECONDS.sleep(20);
            }
            throw new AssertionError("no such frame arrived; got " + all());
        }

        /** Sends the UNSUBSCRIBE of this subscription. */
        void unsubscribe() {
            subscription.unsubscribe();
        }

        /** Whether probe {@code id} arrived within {@code millis}. */
        boolean probed(String id, long millis) throws InterruptedException {
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
            do {
                for (JsonNode frame : mine) {
                    if (isProbe(frame) && id.equals(frame.path("probe").asText())) {
                        return true;
                    }
                }
                TimeUnit.MILLISECONDS.sleep(10);
            } while (System.nanoTime() < until);
            return false;
        }

        List<JsonNode> all() {
            return mine.stream().filter(frame -> !isProbe(frame)).toList();
        }
    }
}
