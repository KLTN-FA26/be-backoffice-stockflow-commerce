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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;

/**
 * The open STOMP sockets, by the account that signed them in, so that a socket can be taken away from a person whose
 * access changed (role screens §C-7, QUYET-DINH A5).
 *
 * <h2>Why close the socket</h2>
 *
 * <p>A subscription is checked once, at SUBSCRIBE ({@link StompAuthenticationInterceptor}); the in-memory broker never
 * asks again. A salesperson whose customer moved to a colleague would keep receiving that customer's conversations on a
 * subscription made before the move, for as long as the socket lives - hours. Checking every outgoing frame is not
 * built; closing the socket is simpler and complete: the client reconnects, and every SUBSCRIBE after that is judged
 * on the access as it is now.</p>
 *
 * <ul>
 *   <li>{@link #closeAll} closes every socket of one account with {@link #ACCESS_CHANGED} (4001
 *       {@code access-changed}); the module that knows the access changed calls it (the chat, when a customer's Sales
 *       owner changes).</li>
 *   <li>Every socket is closed at its token's expiry with {@link #TOKEN_EXPIRED} (4002 {@code token-expired}). A frame
 *       after the expiry was already refused, but a socket that only listens sends none: without this it would keep
 *       receiving on the subscriptions of a token that ended - a cover past its last day, say, until the client
 *       happened to reconnect. With it, access that ended without any event to announce it is gone by the end of
 *       the token at the latest.</li>
 * </ul>
 *
 * <p>It is a {@link WebSocketHandlerDecoratorFactory} ({@link WebSocketConfig}): the decorator holds the transport
 * session from the handshake to its close. Who it belongs to is learnt at {@link SessionConnectedEvent}, when the
 * CONNECT frame has been authenticated - the STOMP session id is the transport session's id. The expiry is scheduled
 * with a {@link org.springframework.scheduling.TaskScheduler} of its own ({@code schedule(task, instant)}, on the
 * application clock), not a {@code @Scheduled} sweep, and cancelled when the socket closes first.</p>
 *
 * <p>In memory, like the broker: one instance of the application (see {@link WebSocketConfig}). Closing a socket that
 * is already closing, or one that is gone, does nothing.</p>
 */
@Component
public class StaffSocketSessions implements WebSocketHandlerDecoratorFactory, DisposableBean {

    /** The close of a socket whose account's access changed: reconnect, and be checked again. */
    public static final CloseStatus ACCESS_CHANGED = new CloseStatus(4001, "access-changed");
    /** The close of a socket whose token expired: reconnect with a fresh one. */
    public static final CloseStatus TOKEN_EXPIRED = new CloseStatus(4002, "token-expired");

    private static final Logger log = LoggerFactory.getLogger(StaffSocketSessions.class);

    private final Object lock = new Object();
    /** Every open transport session, by id; guarded by {@link #lock}, as are the maps below. */
    private final Map<String, WebSocketSession> open = new HashMap<>();
    private final Map<String, UUID> ownerOf = new HashMap<>();
    private final Map<UUID, Set<String>> sessionsOf = new HashMap<>();
    private final Map<String, ScheduledFuture<?>> expiries = new HashMap<>();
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
