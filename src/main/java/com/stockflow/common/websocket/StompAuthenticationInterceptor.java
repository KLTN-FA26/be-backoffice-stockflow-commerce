package com.stockflow.common.websocket;

import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.common.security.SessionValidator;
import com.stockflow.common.security.StockflowJwtAuthenticationConverter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.MessageHandler;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.AbstractSubscribableChannel;
import org.springframework.messaging.support.ExecutorChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

import java.security.Principal;
import java.time.Clock;
import java.util.Optional;

/**
 * Authentication and authorisation of the STOMP socket ({@code /ws}), on the client's inbound channel.
 *
 * <h2>CONNECT: the same token as REST, or a ticket for it</h2>
 *
 * <p>A browser cannot put an {@code Authorization} header on a WebSocket handshake, so the handshake itself is
 * anonymous ({@code ResourceServerSecurityConfig} permits {@code /ws}) and the credential travels in the STOMP CONNECT
 * frame instead, in one of two headers:</p>
 * <ul>
 *   <li>{@code Authorization: Bearer ...} - the access token, decoded by the application's own {@link JwtDecoder}:
 *       signature, expiry and the live session ({@link SessionValidator});</li>
 *   <li>{@code ticket: ...} - a single-use, 30-second ticket from {@code POST /api/v1/chat/socket-tickets}, for a
 *       client whose script never holds the token (the back office keeps it in an HttpOnly cookie behind its BFF).
 *       {@link SocketTickets} redeems it into the claims of the token that asked for it, which are checked as the
 *       decoder would check them, minus the signature: expiry against the clock and the session through the same
 *       {@link SessionValidator}. Any refusal - unknown, expired, already used, the token expired or the session ended
 *       since - is the one code {@value #TICKET_INVALID}, the ERROR frame's {@code message} header (Spring's
 *       {@code StompSubProtocolHandler} sends the exception's message there; no error handler is configured); the
 *       client asks for a new ticket. A CONNECT carrying both headers is judged by its ticket. The ticket is never
 *       logged.</li>
 * </ul>
 *
 * <p>Either way the result is the authentication REST gets, built by {@link StockflowJwtAuthenticationConverter}:
 * roles from the token, permissions and scope from the role matrix (ADR-0008). The principal's name is the account id,
 * which is what user destinations ({@code /user/queue/...}) route by.</p>
 *
 * <h2>SUBSCRIBE and SEND: asked every time</h2>
 *
 * <p>A socket can stay open for hours. The permissions are therefore resolved again on every SUBSCRIBE (cheap: the
 * matrix is cached per role and version), so a revoked grant takes effect at the next subscription, the token's
 * sign-in session is asked again ({@link SessionValidator}: a logout or a role change ended it), and a frame arriving
 * after the token expired is refused: the client reconnects with a fresh one. A SUBSCRIBE reusing an id still kept on
 * the connection is refused: the broker would keep the first, and the registry could not follow it; so is one past
 * {@link StaffSocketSessions#MAX_SUBSCRIPTIONS}, and the socket is closed. An UNSUBSCRIBE lets the registry forget the
 * subscription once the broker has certainly applied it ({@link #afterMessageHandled}). A subscription already made is
 * judged again by the same rule ({@link #wouldAllow}) when a module says the access to it narrowed
 * ({@link LiveSubscriptions}); every SUBSCRIBE is therefore kept in {@link StaffSocketSessions} before it is judged. Whether the caller may read a
 * destination is the owning module's {@link StompDestinationPolicy}; a destination nobody claims is refused, and a
 * client never sends straight to the broker ({@code /topic}, {@code /queue}) - only to {@code /app}. The policies are
 * looked up when a frame arrives, not injected: they are module services, and the broker configuration that holds this
 * interceptor is built before them.</p>
 *
 * <p>When security is switched off ({@code stockflow.security.enabled=false}) there is no decoder, and every CONNECT
 * is refused, with a token or a ticket: the socket serves only signed-in people, and there is nobody to sign in.</p>
 */
@Component
public class StompAuthenticationInterceptor implements ExecutorChannelInterceptor {

    private static final Logger log = LoggerFactory.getLogger(StompAuthenticationInterceptor.class);
    private static final String BEARER = "Bearer ";
    /** The CONNECT header a socket ticket travels in. */
    public static final String TICKET_HEADER = "ticket";
    /** The ERROR frame message of every refused ticket; the client's cue to ask for a new one. */
    public static final String TICKET_INVALID = "WS_TICKET_INVALID";
    private static final String USER_QUEUES = "/user/queue/";
    private static final String APPLICATION = "/app/";

    private final ObjectProvider<JwtDecoder> decoder;
    private final ObjectProvider<StockflowJwtAuthenticationConverter> converter;
    private final CurrentUserProvider users;
    private final ObjectProvider<StompDestinationPolicy> policies;
    private final ObjectProvider<SessionValidator> sessions;
    private final SocketTickets tickets;
    private final StaffSocketSessions sockets;
    private final Clock clock;

    public StompAuthenticationInterceptor(ObjectProvider<JwtDecoder> decoder,
                                          ObjectProvider<StockflowJwtAuthenticationConverter> converter,
                                          CurrentUserProvider users, ObjectProvider<StompDestinationPolicy> policies,
                                          ObjectProvider<SessionValidator> sessions, SocketTickets tickets,
                                          StaffSocketSessions sockets, Clock clock) {
        this.decoder = decoder;
        this.converter = converter;
        this.users = users;
        this.policies = policies;
        this.sessions = sessions;
        this.tickets = tickets;
        this.sockets = sockets;
        this.clock = clock;
    }

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor == null || accessor.getCommand() == null) {
            return message;
        }
        StompCommand command = accessor.getCommand();
        if (command == StompCommand.CONNECT) {
            String ticket = accessor.getFirstNativeHeader(TICKET_HEADER);
            accessor.setUser(ticket != null ? redeem(ticket)
                    : authenticate(accessor.getFirstNativeHeader("Authorization")));
        } else if (command == StompCommand.SUBSCRIBE) {
            String destination = accessor.getDestination();
            String sessionId = accessor.getSessionId();
            String subscriptionId = accessor.getSubscriptionId();
            // Kept before it is judged: a narrowing that commits while this is judged on the older access still finds
            // it when it judges the live subscriptions again (StaffSocketSessions, LiveSubscriptions).
            if (!sockets.subscribing(sessionId, subscriptionId, destination, accessor.getUser())) {
                // An id kept on this socket (or none): the broker would keep the first, and the registry could not
                // tell which destination it judges. Or one subscription too many: the socket is being closed.
                throw new MessageDeliveryException("Not allowed to subscribe to " + destination
                        + ": the subscription id is missing or already in use on this connection, or the connection"
                        + " holds too many subscriptions");
            }
            try {
                CurrentUser user = caller(accessor.getUser(), true);
                if (destination == null || !allowed(user, destination)) {
                    throw new MessageDeliveryException("Not allowed to subscribe to " + destination);
                }
            } catch (RuntimeException refused) {
                sockets.refused(sessionId, subscriptionId);
                throw refused;
            }
        } else if (command == StompCommand.UNSUBSCRIBE) {
            // Forgotten only if the broker certainly applied the SUBSCRIBE already (StaffSocketSessions#unsubscribing).
            sockets.unsubscribing(accessor.getSessionId(), accessor.getSubscriptionId());
        } else if (command == StompCommand.SEND) {
            String destination = accessor.getDestination();
            CurrentUser user = caller(accessor.getUser(), false);
            if (destination == null || !destination.startsWith(APPLICATION)
                    || !policyFor(destination).map(p -> p.maySend(user, destination)).orElse(false)) {
                throw new MessageDeliveryException("Not allowed to send to " + destination);
            }
        }
        return message;
    }

    /**
     * A handler of the inbound channel is done with a frame. For a SUBSCRIBE the registry counts the handlers, so that
     * it knows when the broker holds the subscription for certain and an UNSUBSCRIBE may let it go (review R2-1,
     * {@link StaffSocketSessions#subscribeHandled}). The handlers are the inbound channel's subscribers; a channel that
     * cannot say how many it has gives 0, and the subscription is then kept until its socket closes.
     */
    @Override
    public void afterMessageHandled(Message<?> message, MessageChannel channel, MessageHandler handler,
                                    Exception ex) {
        MessageHeaders headers = message.getHeaders();
        if (SimpMessageHeaderAccessor.getMessageType(headers) != SimpMessageType.SUBSCRIBE) {
            return;
        }
        int handlers = channel instanceof AbstractSubscribableChannel subscribable
                ? subscribable.getSubscribers().size() : 0;
        sockets.subscribeHandled(SimpMessageHeaderAccessor.getSessionId(headers),
                SimpMessageHeaderAccessor.getSubscriptionId(headers), handlers);
    }

    private AbstractAuthenticationToken authenticate(String header) {
        JwtDecoder jwtDecoder = decoder.getIfAvailable();
        StockflowJwtAuthenticationConverter authorities = converter.getIfAvailable();
        if (jwtDecoder == null || authorities == null) {
            log.warn("STOMP CONNECT refused: security is switched off, so nobody can sign in to the socket");
            throw new MessageDeliveryException("Authentication is not available");
        }
        if (header == null || !header.startsWith(BEARER) || header.length() == BEARER.length()) {
            throw new MessageDeliveryException("A bearer token is required to connect");
        }
        try {
            return authorities.convert(jwtDecoder.decode(header.substring(BEARER.length()).strip()));
        } catch (JwtException invalid) {
            throw new MessageDeliveryException("The token is not valid");
        }
    }

    /**
     * The authentication of the token a ticket was issued for: the ticket redeemed (single use), then the checks the
     * decoder makes on a bearer token, minus the signature - expiry, and the live session through the decoder's own
     * {@link SessionValidator} - then the converter, as on the bearer path. See {@link SocketTickets}.
     */
    private AbstractAuthenticationToken redeem(String ticket) {
        StockflowJwtAuthenticationConverter authorities = converter.getIfAvailable();
        SessionValidator sessionCheck = sessions.getIfAvailable();
        if (decoder.getIfAvailable() == null || authorities == null || sessionCheck == null) {
            log.warn("STOMP CONNECT refused: security is switched off, so nobody can sign in to the socket");
            throw new MessageDeliveryException("Authentication is not available");
        }
        Jwt jwt;
        try {
            jwt = tickets.redeem(ticket).orElseThrow(() -> new MessageDeliveryException(TICKET_INVALID));
        } catch (DataAccessException unavailable) {
            // Not "unknown": the ticket may be sound and still in Redis, so the client may try it again.
            log.warn("STOMP CONNECT refused: socket tickets cannot be read ({})",
                    unavailable.getClass().getSimpleName());
            throw new MessageDeliveryException("Authentication is not available");
        }
        if (jwt.getExpiresAt() != null && !jwt.getExpiresAt().isAfter(clock.instant())) {
            throw new MessageDeliveryException(TICKET_INVALID);
        }
        boolean ended;
        try {
            ended = sessionCheck.validate(jwt).hasErrors();
        } catch (JwtException unavailable) {
            log.warn("STOMP CONNECT refused: the session store cannot be read");
            throw new MessageDeliveryException("Authentication is not available");
        }
        if (ended) {
            throw new MessageDeliveryException(TICKET_INVALID);
        }
        return authorities.convert(jwt);
    }

    /**
     * The signed-in caller of a frame, refused when the socket never authenticated or its token has expired since.
     *
     * @param refresh whether to resolve the permissions again from the role matrix (ADR-0008) and ask whether the
     *                token's sign-in session is still live ({@link SessionValidator}, as CONNECT does): a logout, a
     *                role given or taken, a lock - each ends the sessions - refuses every SUBSCRIBE after it and every
     *                recheck of the subscriptions made before it (review finding N-3). A session store that cannot
     *                answer refuses too.
     */
    private CurrentUser caller(Principal principal, boolean refresh) {
        if (!(principal instanceof JwtAuthenticationToken token)) {
            throw new MessageDeliveryException("Not authenticated");
        }
        Jwt jwt = token.getToken();
        if (jwt.getExpiresAt() != null && !jwt.getExpiresAt().isAfter(clock.instant())) {
            throw new MessageDeliveryException("The token has expired; connect again");
        }
        SessionValidator sessionCheck = refresh ? sessions.getIfAvailable() : null;
        if (sessionCheck != null && sessionCheck.validate(jwt).hasErrors()) {
            throw new MessageDeliveryException("The session has ended; sign in again");
        }
        JwtAuthenticationToken current = token;
        StockflowJwtAuthenticationConverter authorities = converter.getIfAvailable();
        if (refresh && authorities != null && authorities.convert(jwt) instanceof JwtAuthenticationToken fresh) {
            current = fresh;
        }
        return users.of(current).orElseThrow(() -> new MessageDeliveryException("Not authenticated"));
    }

    /**
     * Whether a subscription to {@code destination} made on a socket authenticated as {@code principal} would be
     * allowed now: SUBSCRIBE's own rule, with the permissions resolved again and the token's expiry checked, for
     * {@link LiveSubscriptions} to ask of subscriptions already made. Never throws: anything that would refuse a
     * SUBSCRIBE - an expired token, a policy that cannot answer - answers false.
     */
    public boolean wouldAllow(Principal principal, String destination) {
        if (destination == null) {
            return false;
        }
        try {
            return allowed(caller(principal, true), destination);
        } catch (RuntimeException refused) {
            return false;
        }
    }

    /** A user queue is anyone's own; anything else is the owning module's {@link StompDestinationPolicy}'s to say. */
    private boolean allowed(CurrentUser user, String destination) {
        return destination.startsWith(USER_QUEUES)
                || policyFor(destination).map(p -> p.maySubscribe(user, destination)).orElse(false);
    }

    private Optional<StompDestinationPolicy> policyFor(String destination) {
        return policies.orderedStream().filter(policy -> policy.claims(destination)).findFirst();
    }
}
