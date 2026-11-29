package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.common.lock.FallbackLockProvider;
import com.stockflow.common.lock.SchedulerLockFallback;
import com.stockflow.common.websocket.LiveSubscriptions;
import com.stockflow.common.websocket.StaffSocketSessions;
import com.stockflow.common.websocket.StompAuthenticationInterceptor;
import com.stockflow.contracts.CustomerSalesOwnerChanged;
import com.stockflow.contracts.SalesOwnerChangeReason;
import com.stockflow.contracts.SignInSessionsEnded;
import com.stockflow.contracts.StaffCoverCancelled;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.messaging.SessionConnectedEvent;

import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A judgement of the live chat subscriptions that cannot run fails closed (review findings N-2, R2-3): when the access
 * cannot be read - no transaction, no connection, a query that throws - or the judgement cannot even start - the
 * executor refuses it, the day-rollover job's lock store fails - every socket following the destinations concerned is
 * closed unjudged, instead of the failure being logged and the subscription left until midnight or the token's end.
 * The socket registry is the real one; only the transport session, the judge, the database and the lock store are
 * stand-ins. The wiring tests run a handler and the job through the real Spring advice - a listener's transaction,
 * ShedLock's lock - because that is where a failure used to happen before any code of the handler could fail closed.
 */
class SocketRevocationsTest {

    private static final UUID CONVERSATION = UUID.randomUUID();
    private static final UUID OTHER_CONVERSATION = UUID.randomUUID();
    private static final Executor DIRECT = Runnable::run;

    private final StaffSocketSessions sockets = new StaffSocketSessions(Clock.systemUTC());
    private final StompAuthenticationInterceptor judge = mock(StompAuthenticationInterceptor.class);
    private final LiveSubscriptions live = new LiveSubscriptions(sockets, judge);
    private final ConversationRepository conversations = mock(ConversationRepository.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final SocketRevocations revocations = new SocketRevocations(live, sockets, conversations, transactions,
            DIRECT);
    private final UUID followingUser = UUID.randomUUID();
    private WebSocketSession following;
    private WebSocketSession elsewhere;

    @BeforeEach
    void open() throws Exception {
        following = socket("following", "/topic/chat.conversations." + CONVERSATION + ".staff", followingUser);
        elsewhere = socket("elsewhere", "/topic/chat.conversations." + OTHER_CONVERSATION, UUID.randomUUID());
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

        revocations.on(ownerChanged());

        verify(following).close(StaffSocketSessions.ACCESS_CHANGED);
        verify(elsewhere).close(StaffSocketSessions.ACCESS_CHANGED);
        verify(judge, never()).wouldAllow(any(), any());
    }

    @Test
    @DisplayName("R2-3: an owner change whose transaction cannot be opened closes every socket following a "
            + "conversation")
    void anOwnerChangeWithNoTransactionClosesEveryFollower() throws Exception {
        when(transactions.getTransaction(any())).thenThrow(new CannotCreateTransactionException("pool exhausted"));

        revocations.on(ownerChanged());

        verify(following).close(StaffSocketSessions.ACCESS_CHANGED);
        verify(elsewhere).close(StaffSocketSessions.ACCESS_CHANGED);
    }

    @Test
    @DisplayName("R2-3: ended sign-in sessions that cannot be judged close every socket of that account, and only those")
    void endedSessionsThatCannotBeJudgedCloseTheAccountsSockets() throws Exception {
        connected("following", followingUser);
        when(transactions.getTransaction(any())).thenThrow(new CannotCreateTransactionException("pool exhausted"));

        revocations.on(new SignInSessionsEnded(followingUser, Instant.now()));

        verify(following).close(StaffSocketSessions.ACCESS_CHANGED);
        verify(elsewhere, never()).close(any());
    }

    @Test
    @DisplayName("R2-3: a judgement the executor refuses fails closed on the publishing thread")
    void aJudgementTheExecutorRefusesFailsClosed() throws Exception {
        SocketRevocations refusing = new SocketRevocations(live, sockets, conversations, transactions, work -> {
            throw new RejectedExecutionException("queue full");
        });

        refusing.on(coverCancelled());

        verify(following).close(StaffSocketSessions.ACCESS_CHANGED);
        verify(elsewhere).close(StaffSocketSessions.ACCESS_CHANGED);
        verify(transactions, never()).getTransaction(any());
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

    // ------------------------------------------------------------------ through the real advice

    @Test
    @DisplayName("R2-3 (a): a cover cancelled while no transaction can be had, delivered through Spring's listener "
            + "advice after the commit, still closes the sockets following a conversation")
    void aListenerWhoseTransactionCannotOpenStillFailsClosed() throws Exception {
        when(transactions.getTransaction(any())).thenThrow(new CannotCreateTransactionException("pool exhausted"));
        try (AnnotationConfigApplicationContext context = context(ListenerAdvice.class)) {
            context.refresh();

            new TransactionTemplate(new CommittingTransactions())
                    .executeWithoutResult(status -> context.publishEvent(coverCancelled()));
        }

        verify(following).close(StaffSocketSessions.ACCESS_CHANGED);
        verify(elsewhere).close(StaffSocketSessions.ACCESS_CHANGED);
    }

    @Test
    @DisplayName("R2-3 (b): the day-rollover job whose lock store fails closes every socket following a conversation "
            + "before the failure reaches the scheduler")
    void theDayRolloverWhoseLockStoreFailsClosesEveryFollower() throws Exception {
        LockProvider store = mock(LockProvider.class);
        CannotGetJdbcConnectionException down = new CannotGetJdbcConnectionException("lock store down");
        when(store.lock(any())).thenThrow(down);
        try (AnnotationConfigApplicationContext context = lockedContext(store, name -> false)) {
            assertThatThrownBy(() -> context.getBean(SocketRevocations.class).atDayRollover()).isSameAs(down);
        }

        verify(following).close(StaffSocketSessions.ACCESS_CHANGED);
        verify(elsewhere).close(StaffSocketSessions.ACCESS_CHANGED);
        verify(judge, never()).wouldAllow(any(), any());
    }

    @Test
    @DisplayName("R2-3 (b): the day-rollover job whose lock another instance holds is skipped here, closing nothing")
    void theDayRolloverHeldElsewhereIsSkipped() throws Exception {
        LockProvider store = mock(LockProvider.class);
        when(store.lock(any())).thenReturn(Optional.empty());
        try (AnnotationConfigApplicationContext context = lockedContext(store, name -> true)) {
            context.getBean(SocketRevocations.class).atDayRollover();
        }

        verify(following, never()).close(any());
        verify(elsewhere, never()).close(any());
        verify(judge, never()).wouldAllow(any(), any());
    }

    /** {@code SocketRevocations} as the application builds it, around this test's registry and stand-ins. */
    private AnnotationConfigApplicationContext context(Class<?> advice) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.register(advice);
        context.registerBean(LiveSubscriptions.class, () -> live);
        context.registerBean(ConversationRepository.class, () -> conversations);
        context.registerBean(PlatformTransactionManager.class, () -> transactions);
        context.registerBean("applicationTaskExecutor", Executor.class, () -> DIRECT);
        context.registerBean(StaffSocketSessions.class, () -> sockets);
        context.registerBean(SocketRevocations.class);
        return context;
    }

    private AnnotationConfigApplicationContext lockedContext(LockProvider store, Predicate<String> heldByAnyone) {
        AnnotationConfigApplicationContext context = context(LockAdvice.class);
        context.registerBean(DayRolloverLockFallback.class);
        context.registerBean(LockProvider.class, () -> new FallbackLockProvider(store,
                () -> context.getBeanProvider(SchedulerLockFallback.class).orderedStream().toList(), heldByAnyone));
        context.refresh();
        return context;
    }

    private static CustomerSalesOwnerChanged ownerChanged() {
        return new CustomerSalesOwnerChanged(UUID.randomUUID(), null, UUID.randomUUID(),
                SalesOwnerChangeReason.WORKLOAD, null, false, null, Instant.now());
    }

    private static StaffCoverCancelled coverCancelled() {
        return new StaffCoverCancelled(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Instant.now());
    }

    /** An open transport session holding one subscription, id {@code s-1}, of {@code user}. */
    private WebSocketSession socket(String id, String destination, UUID user) throws Exception {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        when(session.isOpen()).thenReturn(true);
        sockets.decorate(mock(WebSocketHandler.class)).afterConnectionEstablished(session);
        Principal principal = user::toString;
        assertThat(sockets.subscribing(id, "s-1", destination, principal)).isTrue();
        return session;
    }

    /** The socket's CONNECT authenticated as {@code user}, so that it is that account's. */
    private void connected(String sessionId, UUID user) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.CONNECTED);
        accessor.setSessionId(sessionId);
        Principal principal = user::toString;
        sockets.connected(new SessionConnectedEvent(this,
                MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders()), principal));
    }

    /** The listener advice: transactions and transactional event listeners, as the application has them. */
    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class ListenerAdvice {
    }

    /** ShedLock's method advice, as the application has it ({@code SchedulerLockConfig}). */
    @Configuration(proxyBeanMethods = false)
    @EnableSchedulerLock(defaultLockAtMostFor = "PT1M")
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    static class LockAdvice {
    }

    /** A transaction that only commits: what the publisher of an event has, with no database behind it. */
    private static final class CommittingTransactions extends AbstractPlatformTransactionManager {

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }
}
