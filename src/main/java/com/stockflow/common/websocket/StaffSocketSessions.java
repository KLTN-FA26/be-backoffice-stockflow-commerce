package com.stockflow.common.websocket;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.handler.WebSocketHandlerDecoratorFactory;
import org.springframework.web.socket.messaging.SessionConnectedEvent;

import java.io.IOException;
import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.function.Predicate;

/**
 * The open STOMP sockets, by the account that signed them in, and what each one is subscribed to - so that a socket can
 * be taken away from a person whose access changed (role screens §C-7, QUYET-DINH A5).
 *
 * <h2>Why close the socket</h2>
 *
 * <p>A subscription is checked at SUBSCRIBE ({@link StompAuthenticationInterceptor}); the in-memory broker never asks
 * again. A salesperson whose customer moved to a colleague would keep receiving that customer's conversations on a
 * subscription made before the move, for as long as the socket lives - hours. Checking every outgoing frame is not
 * built; closing the socket is simpler and complete: the client reconnects, and every SUBSCRIBE after that is judged
 * on the access as it is now.</p>
 *
 * <ul>
 *   <li>{@link LiveSubscriptions#recheck} judges the live subscriptions to some destinations again, as SUBSCRIBE judges
 *       them, and closes with {@link #ACCESS_CHANGED} (4001 {@code access-changed}) each socket holding one that would
 *       now be refused - only those, once each. The module that knows the access narrowed asks it (the chat: a
 *       customer gets an owner, a conversation changes hands or ends, a cover ends). For that, every subscription is
 *       kept here from the moment its SUBSCRIBE arrives ({@link #subscribing}): recorded <i>before</i> it is judged, so
 *       a narrowing that commits while it is being judged on the older access still finds it when it asks again.</li>
 *   <li>{@link #closeAll} closes every socket of one account with {@link #ACCESS_CHANGED}: for a person whose access
 *       ended altogether (an account locked).</li>
 *   <li>Every socket is closed at its token's expiry with {@link #TOKEN_EXPIRED} (4002 {@code token-expired}). A frame
 *       after the expiry was already refused, but a socket that only listens sends none: without this it would keep
 *       receiving on the subscriptions of a token that ended. With it, access that ended without any event to
 *       announce it is gone by the end of the token at the latest.</li>
 * </ul>
 *
 * <p>It is a {@link WebSocketHandlerDecoratorFactory} ({@link WebSocketConfig}): the decorator holds the transport
 * session from the handshake to its close. Who it belongs to is learnt at {@link SessionConnectedEvent}, when the
 * CONNECT frame has been authenticated - the STOMP session id is the transport session's id. The expiry is scheduled
 * with a {@link org.springframework.scheduling.TaskScheduler} of its own ({@code schedule(task, instant)}, on the
 * application clock), not a {@code @Scheduled} sweep, and cancelled when the socket closes first.</p>
 *
 * <p>In memory, like the broker: one instance of the application (see {@link WebSocketConfig}). Closing a socket that
 * is already closing, or one that is gone, does nothing; a socket's subscriptions are forgotten with it.</p>
 */
@Component
public class StaffSocketSessions implements WebSocketHandlerDecoratorFactory, DisposableBean {

    /** The close of a socket whose account's access changed: reconnect, and be checked again. */
    public static final CloseStatus ACCESS_CHANGED = new CloseStatus(4001, "access-changed");
    /** The close of a socket whose token expired: reconnect with a fresh one. */
    public static final CloseStatus TOKEN_EXPIRED = new CloseStatus(4002, "token-expired");

    /**
     * One live subscription: the socket, the client's subscription id, where to, and the principal of the socket that
     * asked (the authentication its CONNECT produced), with which it is judged again.
     */
    public record Subscription(String sessionId, String subscriptionId, String destination, Principal principal) {
    }

    private static final Logger log = LoggerFactory.getLogger(StaffSocketSessions.class);

    private final Object lock = new Object();
    /** Every open transport session, by id; guarded by {@link #lock}, as are the maps below. */
    private final Map<String, WebSocketSession> open = new HashMap<>();
    private final Map<String, UUID> ownerOf = new HashMap<>();
    private final Map<UUID, Set<String>> sessionsOf = new HashMap<>();
    private final Map<String, ScheduledFuture<?>> expiries = new HashMap<>();
    /** Session id, then subscription id. */
    private final Map<String, Map<String, Subscription>> subscriptionsOf = new HashMap<>();
    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();

    public StaffSocketSessions(Clock clock) {
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("stomp-expiry-");
        scheduler.setDaemon(true);
        scheduler.setClock(clock);
        scheduler.initialize();
    }

    @Override
    public WebSocketHandler decorate(WebSocketHandler handler) {
        return new WebSocketHandlerDecorator(handler) {
            @Override
            public void afterConnectionEstablished(WebSocketSession session) throws Exception {
                synchronized (lock) {
                    open.put(session.getId(), session);
                }
                super.afterConnectionEstablished(session);
            }

            @Override
            public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
                forget(session.getId());
                super.afterConnectionClosed(session, status);
            }
        };
    }

    /**
     * A socket's CONNECT was authenticated: it is now this account's, and it ends with its token. Public, as every
     * listener method must be to be called through the proxy.
     */
    @EventListener
    public void connected(SessionConnectedEvent event) {
        String sessionId = StompHeaderAccessor.wrap(event.getMessage()).getSessionId();
        UUID account = accountOf(event.getUser());
        if (sessionId == null || account == null) {
            return;
        }
        Instant expiresAt = expiryOf(event.getUser());
        synchronized (lock) {
            if (!open.containsKey(sessionId)) {
                return;
            }
            ownerOf.put(sessionId, account);
            sessionsOf.computeIfAbsent(account, any -> new HashSet<>()).add(sessionId);
            if (expiresAt != null) {
                expiries.put(sessionId, scheduler.schedule(() -> close(sessionId, TOKEN_EXPIRED), expiresAt));
            }
        }
    }

    /**
     * A SUBSCRIBE arrived and is about to be judged: kept from now on, until the SUBSCRIBE is refused
     * ({@link #refused}) or the socket closes. Called before the judgement, never after (see the class javadoc).
     *
     * <p>What is kept here must hold every subscription the broker holds, or a recheck misses one (review finding
     * N-1). It is kept as a superset, which needs no agreement on order with the broker - the broker handles one
     * socket's frames on a pool of threads and may apply them in another order than they were checked here:</p>
     * <ul>
     *   <li>an entry is added before the broker can have the subscription, and removed only when the broker cannot
     *       have it - the SUBSCRIBE refused before it was passed on, or the socket gone with all of it;</li>
     *   <li>an UNSUBSCRIBE removes nothing here: it might reach the broker before the SUBSCRIBE it ends. A subscription
     *       the client ended is still judged at a recheck, and at worst closes a socket that no longer needed it - the
     *       client reconnects;</li>
     *   <li>an id is used once per socket: the broker keeps the <i>first</i> subscription under an id
     *       ({@code putIfAbsent}), and a second SUBSCRIBE reusing it - STOMP 1.2 wants ids unique per connection, and
     *       stomp.js never reuses one - is refused, so an entry here is never replaced by another destination;</li>
     *   <li>no id, no destination, no principal, a socket that is gone: refused.</li>
     * </ul>
     *
     * @return whether it is kept and may be judged; false - refuse the SUBSCRIBE
     */
    public boolean subscribing(String sessionId, String subscriptionId, String destination, Principal principal) {
        if (sessionId == null || subscriptionId == null || destination == null || principal == null) {
            return false;
        }
        synchronized (lock) {
            if (!open.containsKey(sessionId)) {
                return false;
            }
            Map<String, Subscription> theirs = subscriptionsOf.computeIfAbsent(sessionId, any -> new LinkedHashMap<>());
            if (theirs.containsKey(subscriptionId)) {
                return false;
            }
            theirs.put(subscriptionId, new Subscription(sessionId, subscriptionId, destination, principal));
            return true;
        }
    }

    /**
     * The SUBSCRIBE kept by {@link #subscribing} was refused before it was passed on to the broker: the broker never
     * holds it. Not for an UNSUBSCRIBE (see {@link #subscribing}).
     */
    public void refused(String sessionId, String subscriptionId) {
        if (sessionId == null || subscriptionId == null) {
            return;
        }
        synchronized (lock) {
            Map<String, Subscription> theirs = subscriptionsOf.get(sessionId);
            if (theirs != null) {
                theirs.remove(subscriptionId);
                if (theirs.isEmpty()) {
                    subscriptionsOf.remove(sessionId);
                }
            }
        }
    }

    /** The live subscriptions whose destination {@code destinations} accepts, of every open socket. */
    public List<Subscription> subscriptions(Predicate<String> destinations) {
        return subscriptionsWhere(subscription -> destinations.test(subscription.destination()));
    }

    /** The live subscriptions {@code wanted} accepts, of every open socket. */
    public List<Subscription> subscriptionsWhere(Predicate<Subscription> wanted) {
        List<Subscription> found = new ArrayList<>();
        synchronized (lock) {
            for (Map<String, Subscription> theirs : subscriptionsOf.values()) {
                for (Subscription subscription : theirs.values()) {
                    if (wanted.test(subscription)) {
                        found.add(subscription);
                    }
                }
            }
        }
        return found;
    }

    /**
     * Closes every open socket of {@code userId} with {@link #ACCESS_CHANGED}; the client reconnects and every
     * subscription is checked again. Never throws.
     *
     * @param reason why, for the log
     * @return how many sockets were closed
     */
    public int closeAll(UUID userId, String reason) {
        if (userId == null) {
            return 0;
        }
        List<String> sessions;
        synchronized (lock) {
            sessions = List.copyOf(sessionsOf.getOrDefault(userId, Set.of()));
        }
        int closed = 0;
        for (String sessionId : sessions) {
            if (close(sessionId, ACCESS_CHANGED)) {
                closed++;
            }
        }
        if (closed > 0) {
            log.info("Closed {} socket(s) of account {}: {}", closed, userId, reason);
        }
        return closed;
    }

    /**
     * Closes one socket with {@link #ACCESS_CHANGED}. Never throws.
     *
     * @return whether it was open and is now closing
     */
    public boolean closeSession(String sessionId, String reason) {
        boolean closed = close(sessionId, ACCESS_CHANGED);
        if (closed) {
            log.info("Closed socket {}: {}", sessionId, reason);
        }
        return closed;
    }

    @Override
    public void destroy() {
        scheduler.shutdown();
    }

    private boolean close(String sessionId, CloseStatus status) {
        WebSocketSession session;
        synchronized (lock) {
            session = open.get(sessionId);
        }
        if (session == null || !session.isOpen()) {
            forget(sessionId);
            return false;
        }
        try {
            session.close(status);
            return true;
        } catch (IOException | RuntimeException failed) {
            log.warn("Socket {} could not be closed ({}): {}", sessionId, status.getCode(),
                    failed.getClass().getSimpleName());
            return false;
        }
    }

    private void forget(String sessionId) {
        synchronized (lock) {
            open.remove(sessionId);
            subscriptionsOf.remove(sessionId);
            UUID account = ownerOf.remove(sessionId);
            if (account != null) {
                Set<String> theirs = sessionsOf.get(account);
                if (theirs != null) {
                    theirs.remove(sessionId);
                    if (theirs.isEmpty()) {
                        sessionsOf.remove(account);
                    }
                }
            }
            ScheduledFuture<?> expiry = expiries.remove(sessionId);
            if (expiry != null) {
                expiry.cancel(false);
            }
        }
    }

    /** The account a socket's principal is: its name is the account id ({@link StompAuthenticationInterceptor}). */
    private static UUID accountOf(Principal principal) {
        if (principal == null || principal.getName() == null) {
            return null;
        }
        try {
            return UUID.fromString(principal.getName());
        } catch (IllegalArgumentException notAnAccount) {
            return null;
        }
    }

    private static Instant expiryOf(Principal principal) {
        return principal instanceof JwtAuthenticationToken token ? token.getToken().getExpiresAt() : null;
    }
}
