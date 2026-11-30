package com.stockflow.common.websocket;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;

import java.security.Principal;
import java.time.Clock;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Review R2-1: the registry of live subscriptions stays bounded without forgetting a subscription the broker may hold
 * (N-1). An UNSUBSCRIBE lets an entry go once every handler of the inbound channel has applied its SUBSCRIBE; before
 * that the entry stays, and its id stays taken. A socket is kept to {@link StaffSocketSessions#MAX_SUBSCRIPTIONS}.
 */
class StaffSocketSessionsTest {

    /** The inbound channel's handlers: the annotation methods, the user destinations, the broker. */
    private static final int HANDLERS = 3;
    private static final String TOPIC = "/topic/chat.conversations." + UUID.randomUUID() + ".staff";

    private final StaffSocketSessions sockets = new StaffSocketSessions(Clock.systemUTC());
    private final Principal user = () -> UUID.randomUUID().toString();
    private WebSocketSession socket;

    @BeforeEach
    void open() throws Exception {
        socket = mock(WebSocketSession.class);
        when(socket.getId()).thenReturn("socket");
        when(socket.isOpen()).thenReturn(true);
        sockets.decorate(mock(WebSocketHandler.class)).afterConnectionEstablished(socket);
    }

    @AfterEach
    void close() {
        sockets.destroy();
    }

    @Test
    @DisplayName("R2-1: a thousand subscribe/unsubscribe cycles keep the registry at one entry and the socket open")
    void subscribeUnsubscribeCyclesKeepTheRegistrySmall() throws Exception {
        for (int i = 0; i < 1_000; i++) {
            String id = "sub-" + i;
            assertThat(sockets.subscribing("socket", id, TOPIC, user)).as("SUBSCRIBE %d", i).isTrue();
            applied(id);
            assertThat(sockets.unsubscribing("socket", id)).isTrue();
        }
        assertThat(sockets.subscribing("socket", "last", TOPIC, user)).isTrue();

        assertThat(sockets.subscriptions(destination -> true)).hasSize(1);
        verify(socket, never()).close(any());
    }

    @Test
    @DisplayName("R2-1 / N-1: an UNSUBSCRIBE that may overtake its SUBSCRIBE in the broker forgets nothing, and the id "
            + "stays taken")
    void anUnsubscribeBeforeTheSubscribeIsAppliedKeepsTheEntry() {
        assertThat(sockets.subscribing("socket", "s-1", TOPIC, user)).isTrue();
        sockets.subscribeHandled("socket", "s-1", HANDLERS);
        sockets.subscribeHandled("socket", "s-1", HANDLERS);   // the broker's own task not done yet

        assertThat(sockets.unsubscribing("socket", "s-1")).isFalse();

        assertThat(sockets.subscriptions(destination -> true)).extracting(StaffSocketSessions.Subscription::destination)
                .containsExactly(TOPIC);
        assertThat(sockets.subscribing("socket", "s-1", "/user/queue/chat", user)).as("id still taken").isFalse();
    }

    @Test
    @DisplayName("R2-1: a channel that cannot say how many handlers it has never lets an entry go")
    void unknownHandlersNeverLetAnEntryGo() {
        assertThat(sockets.subscribing("socket", "s-1", TOPIC, user)).isTrue();
        sockets.subscribeHandled("socket", "s-1", 0);

        assertThat(sockets.unsubscribing("socket", "s-1")).isFalse();
        assertThat(sockets.subscriptions(destination -> true)).hasSize(1);
    }

    @Test
    @DisplayName("R2-1: the SUBSCRIBE past the cap is refused and the socket closed; the ones before it stay judged")
    void theSubscribePastTheCapClosesTheSocket() throws Exception {
        for (int i = 0; i < StaffSocketSessions.MAX_SUBSCRIPTIONS; i++) {
            assertThat(sockets.subscribing("socket", "sub-" + i, TOPIC, user)).isTrue();
        }
        verify(socket, never()).close(any());

        assertThat(sockets.subscribing("socket", "one-too-many", TOPIC, user)).isFalse();

        verify(socket).close(StaffSocketSessions.TOO_MANY_SUBSCRIPTIONS);
        assertThat(sockets.subscriptions(destination -> true)).hasSize(StaffSocketSessions.MAX_SUBSCRIPTIONS);
    }

    @Test
    @DisplayName("R2-1: a narrowing does not close a socket for a destination it has left; it does for one it follows")
    void aNarrowingIgnoresADestinationTheSocketLeft() throws Exception {
        StompAuthenticationInterceptor judge = mock(StompAuthenticationInterceptor.class);
        LiveSubscriptions live = new LiveSubscriptions(sockets, judge);
        assertThat(sockets.subscribing("socket", "s-1", TOPIC, user)).isTrue();
        applied("s-1");
        assertThat(sockets.unsubscribing("socket", "s-1")).isTrue();

        assertThat(live.recheck(TOPIC::equals, "test: narrowed")).isZero();
        verify(judge, never()).wouldAllow(any(), any());
        verify(socket, never()).close(any());

        assertThat(sockets.subscribing("socket", "s-2", TOPIC, user)).isTrue();
        assertThat(live.recheck(TOPIC::equals, "test: narrowed")).isEqualTo(1);
        verify(socket).close(StaffSocketSessions.ACCESS_CHANGED);
    }

    private void applied(String id) {
        for (int handler = 0; handler < HANDLERS; handler++) {
            sockets.subscribeHandled("socket", id, HANDLERS);
        }
    }
}
