package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.common.websocket.LiveSubscriptions;
import com.stockflow.common.websocket.StaffSocketSessions;
import com.stockflow.common.websocket.StompAuthenticationInterceptor;
import com.stockflow.contracts.CustomerSalesOwnerChanged;
import com.stockflow.contracts.SalesOwnerChangeReason;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;

import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A judgement of the live chat subscriptions that cannot run fails closed (review finding N-2): when the access cannot
 * be read - no transaction, no connection, a query that throws - every socket following the destinations concerned is
 * closed unjudged, instead of the failure being logged and the subscription left until midnight or the token's end.
 * The socket registry is the real one; only the transport session, the judge and the database are stand-ins.
 */
class SocketRevocationsTest {

    private static final UUID CONVERSATION = UUID.randomUUID();
    private static final UUID OTHER_CONVERSATION = UUID.randomUUID();

    private final StaffSocketSessions sockets = new StaffSocketSessions(Clock.systemUTC());
    private final StompAuthenticationInterceptor judge = mock(StompAuthenticationInterceptor.class);
    private final ConversationRepository conversations = mock(ConversationRepository.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final SocketRevocations revocations = new SocketRevocations(new LiveSubscriptions(sockets, judge),
            sockets, conversations, transactions);
    private WebSocketSession following;
    private WebSocketSession elsewhere;

    @BeforeEach
    void open() throws Exception {
        following = socket("following", "/topic/chat.conversations." + CONVERSATION + ".staff");
        elsewhere = socket("elsewhere", "/topic/chat.conversations." + OTHER_CONVERSATION);
    }

    @AfterEach
    void close() {
        sockets.destroy();
    }

    @Test
    @DisplayName("N-2: a conversation's recheck that cannot get a transaction closes the sockets following it, "
            + "unjudged, and leaves the others")
    void aRecheckThatCannotStartClosesTheSocketsFollowingTheConversation() throws Exception {
        when(transactions.getTransaction(any())).thenThrow(new CannotCreateTransactionException("pool exhausted"));

        revocations.afterCommit(CONVERSATION, "test: handed back");

        verify(following).close(StaffSocketSessions.ACCESS_CHANGED);
        verify(elsewhere, never()).close(any());
        verify(judge, never()).wouldAllow(any(), any());
    }

    @Test
    @DisplayName("N-2: an owner change whose conversations cannot be read closes every socket following a "
            + "conversation, since which are the customer's cannot be told")
    void anOwnerChangeThatCannotReadTheConversationsClosesEveryFollower() throws Exception {
        when(conversations.findAllById(anyCollection())).thenThrow(new IllegalStateException("database gone"));

        revocations.on(new CustomerSalesOwnerChanged(UUID.randomUUID(), null, UUID.randomUUID(),
                SalesOwnerChangeReason.WORKLOAD, null, false, null, Instant.now()));

        verify(following).close(StaffSocketSessions.ACCESS_CHANGED);
        verify(elsewhere).close(StaffSocketSessions.ACCESS_CHANGED);
        verify(judge, never()).wouldAllow(any(), any());
    }

    @Test
    @DisplayName("N-1: a SUBSCRIBE reusing a live id on the same socket is not kept, and the first stays judged")
    void aReusedSubscriptionIdIsNotKept() {
        Principal user = () -> UUID.randomUUID().toString();

        boolean reused = sockets.subscribing("following", "s-1", "/user/queue/chat", user);

        assertThat(reused).isFalse();
        assertThat(sockets.subscriptions(destination -> true)).extracting(StaffSocketSessions.Subscription::destination)
                .contains("/topic/chat.conversations." + CONVERSATION + ".staff").doesNotContain("/user/queue/chat");
    }

    /** An open transport session holding one subscription, id {@code s-1}. */
    private WebSocketSession socket(String id, String destination) throws Exception {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        when(session.isOpen()).thenReturn(true);
        sockets.decorate(mock(WebSocketHandler.class)).afterConnectionEstablished(session);
        Principal user = () -> UUID.randomUUID().toString();
        assertThat(sockets.subscribing(id, "s-1", destination, user)).isTrue();
        return session;
    }
}
