package com.stockflow.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.chat.ChatScopeRows.Portal;
import com.stockflow.common.security.Role;
import com.stockflow.common.websocket.StaffSocketSessions;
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
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The chat's socket keeps to who reads (role screens §C-6, §C-7; QUYET-DINH A4, A5), on a real port: the staff queue
 * topic says only that a conversation changed, its full row goes to the user queues of those who read it as theirs; a
 * salesperson who may not read a conversation cannot subscribe to its topics nor signal typing in it; when the
 * customer changes hands the former owner's socket is closed (4001) and nothing more reaches it, and a socket ends at
 * its token's expiry (4002); a mentioned reader is pushed the note.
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

    @LocalServerPort int port;
    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired ApplicationContext context;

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
        Frames ownersInbox = owners.subscribe("/topic/chat.inbox");
        Frames ownersQueue = owners.subscribe("/user/queue/chat");
        Socket others = connect(otherSales, Role.SALES_STAFF);
        Frames othersInbox = others.subscribe("/topic/chat.inbox");
        Frames othersQueue = others.subscribe("/user/queue/chat");
        settle();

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
        settle();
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

        assertThat(refused(otherSales, Role.SALES_STAFF, "/topic/chat.conversations." + conversation))
                .as("the conversation's topic").isTrue();
        assertThat(refused(otherSales, Role.SALES_STAFF, "/topic/chat.conversations." + conversation + ".staff"))
                .as("its staff topic").isTrue();
        assertThat(refused(owner, Role.SALES_STAFF, "/topic/chat.conversations." + conversation + ".staff"))
                .as("the owner").isFalse();
        assertThat(refused(manager, Role.SALES_MANAGER, "/topic/chat.conversations." + conversation + ".staff"))
                .as("a chat supervisor").isFalse();
    }

    @Test
    @DisplayName("C-6: another salesperson's typing SEND into the conversation is refused, and nobody sees it")
    void aForeignTypingSignalIsRefused() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = rows.openThroughTheRouter(alice);
        Socket owners = connect(owner, Role.SALES_STAFF);
        Frames topic = owners.subscribe("/topic/chat.conversations." + conversation);
        Socket others = connect(otherSales, Role.SALES_STAFF);
        settle();

        others.session.send("/app/chat.conversations." + conversation + ".typing", Map.of("typing", true));

        assertThat(others.awaitRefusal()).isTrue();
        settle();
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
        former.subscribe("/topic/chat.conversations." + active);
        settle();

        rows.change(alice, otherSales, manager);

        assertThat(former.awaitClose().getCode()).isEqualTo(StaffSocketSessions.ACCESS_CHANGED.getCode());
        Await.until("the open conversation follows the new owner", ChatScopeRows.WAIT,
                () -> otherSales.equals(rows.agentOf(active)));
        settle();
        assertThat(refused(owner, Role.SALES_STAFF, "/topic/chat.conversations." + active))
                .as("the moved conversation").isTrue();
        assertThat(refused(owner, Role.SALES_STAFF, "/topic/chat.conversations." + ended + ".staff"))
                .as("the ended one, still assigned to A").isTrue();
        assertThat(refused(otherSales, Role.SALES_STAFF, "/topic/chat.conversations." + ended + ".staff"))
                .as("B reads the history").isFalse();
    }

    @Test
    @DisplayName("C-7: after a reassignment mid-subscription, no frame of the conversation reaches the former owner; "
            + "the new owner receives them")
    void framesStopReachingTheFormerOwnerAfterAReassignment() throws Exception {
        Portal alice = owned(owner);
        UUID conversation = rows.openThroughTheRouter(alice);
        Socket former = connect(owner, Role.SALES_STAFF);
        Frames formerTopic = former.subscribe("/topic/chat.conversations." + conversation);
        settle();
        customerWrites(alice, conversation, "Truoc khi chuyen");
        formerTopic.await(frame -> "Truoc khi chuyen".equals(frame.path("data").path("body").asText(null)));

        rows.change(alice, otherSales, manager);
        former.awaitClose();
        Await.until("the conversation follows the new owner", ChatScopeRows.WAIT,
                () -> otherSales.equals(rows.agentOf(conversation)));
        Socket next = connect(otherSales, Role.SALES_STAFF);
        Frames nextTopic = next.subscribe("/topic/chat.conversations." + conversation);
        settle();
        customerWrites(alice, conversation, "Sau khi chuyen");

        nextTopic.await(frame -> "Sau khi chuyen".equals(frame.path("data").path("body").asText(null)));
        settle();
        assertThat(former.all()).noneMatch(frame -> frame.toString().contains("Sau khi chuyen"));
    }

    @Test
    @DisplayName("C-7: a socket is closed at its token's expiry with 4002 token-expired")
    void aSocketIsClosedAtItsTokensExpiry() throws Exception {
        Instant expiry = Instant.now().plusSeconds(3);
        Socket socket = connect(TestTokens.bearer(decoder, owner, Map.of(JwtClaimNames.EXP, expiry),
                Role.SALES_STAFF.authority()));
        socket.subscribe("/topic/chat.inbox");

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
        Frames queue = managers.subscribe("/user/queue/chat");
        settle();

        String note = "Anh xem giup " + UUID.randomUUID();
        http.asRole(Role.SALES_STAFF, owner, post(STAFF + "/" + conversation + "/notes")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"" + note + "\",\"mentions\":[\"" + manager + "\"]}"))
                .andExpect(status().isCreated());

        JsonNode pushed = queue.await(frame -> note.equals(frame.path("data").path("body").asText(null)));
        assertThat(pushed.path("data").path("kind").asText()).isEqualTo("INTERNAL_NOTE");
    }

    // ---- helpers

    private Portal owned(UUID salesOwner) {
        Portal portal = rows.portal();
        rows.own(portal, salesOwner);
        return portal;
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

    private void move(UUID agent, UUID conversation, String target) throws Exception {
        http.asRole(Role.SALES_STAFF, agent, post(STAFF + "/" + conversation + "/status")
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"" + target + "\"}"))
                .andExpect(status().isOk());
    }

    /** Whether a fresh socket of {@code user} is refused the subscription (an ERROR frame, the socket closed). */
    private boolean refused(UUID user, Role role, String destination) throws Exception {
        Socket socket = connect(user, role);
        socket.subscribe(destination);
        return socket.awaitRefusal(Duration.ofSeconds(3));
    }

    /** SUBSCRIBE frames are handled on the broker's inbound executor: let them land before the first push. */
    private static void settle() throws InterruptedException {
        TimeUnit.MILLISECONDS.sleep(800);
    }

    private Socket connect(UUID user, Role role) throws Exception {
        return connect(TestTokens.bearer(decoder, user, role));
    }

    private Socket connect(String bearer) throws Exception {
        ClosingClient transport = new ClosingClient();
        WebSocketStompClient client = new WebSocketStompClient(transport);
        MappingJackson2MessageConverter converter = new MappingJackson2MessageConverter();
        converter.setObjectMapper(json);
        client.setMessageConverter(converter);
        Socket socket = new Socket(transport);
        StompHeaders headers = new StompHeaders();
        headers.add("Authorization", bearer);
        socket.session = client.connectAsync("ws://localhost:" + port + "/ws", new WebSocketHttpHeaders(), headers,
                socket).get(WAIT_SECONDS, TimeUnit.SECONDS);
        sessions.add(socket.session);
        return socket;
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

    /** One socket: every frame it received, whether the server refused it something, how it was closed. */
    private final class Socket extends StompSessionHandlerAdapter {

        private final ClosingClient transport;
        private final List<JsonNode> seen = new CopyOnWriteArrayList<>();
        private final CompletableFuture<Boolean> refused = new CompletableFuture<>();
        private StompSession session;

        Socket(ClosingClient transport) {
            this.transport = transport;
        }

        Frames subscribe(String destination) {
            Frames frames = new Frames(seen);
            session.subscribe(destination, frames);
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

        boolean awaitRefusal() {
            return awaitRefusal(Duration.ofSeconds(WAIT_SECONDS));
        }

        boolean awaitRefusal(Duration within) {
            try {
                return refused.get(within.toMillis(), TimeUnit.MILLISECONDS)
                        || transport.closed.isDone();
            } catch (Exception none) {
                return transport.closed.isDone();
            }
        }

        CloseStatus awaitClose() throws Exception {
            return transport.closed.get(WAIT_SECONDS, TimeUnit.SECONDS);
        }

        List<JsonNode> all() {
            return List.copyOf(seen);
        }
    }

    /** The frames of one subscription. */
    private static final class Frames implements StompFrameHandler {

        private final BlockingQueue<JsonNode> received = new LinkedBlockingQueue<>();
        private final List<JsonNode> mine = new CopyOnWriteArrayList<>();
        private final List<JsonNode> socket;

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
                received.add(node);
                mine.add(node);
                socket.add(node);
            }
        }

        JsonNode await(java.util.function.Predicate<JsonNode> wanted) throws InterruptedException {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
            while (System.nanoTime() < until) {
                JsonNode frame = received.poll(200, TimeUnit.MILLISECONDS);
                if (frame != null && wanted.test(frame)) {
                    return frame;
                }
            }
            throw new AssertionError("no such frame arrived; got " + mine);
        }

        List<JsonNode> all() {
            return List.copyOf(mine);
        }
    }
}
