package com.stockflow.contracts;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Published by <b>identity</b> when sign-in sessions of an account ended before their time: a logout, "sign out my
 * other devices", a password reset or change that signs out elsewhere, a role given or taken (a token names the roles
 * held at sign-in, so the sessions end with the change), an account locked or disabled. A REST request on such a
 * session is refused at once ({@code SessionValidator}); what else holds a connection opened with one must let it go
 * too: {@code chat} judges again every live socket subscription of the account, and a socket whose session ended is
 * closed (role screens §C-7, QUYET-DINH A5).
 *
 * <p>It says which account, not which sessions: whoever listens judges each connection by the session its own token
 * names, so a session kept ("sign out the others") keeps its connections. Published inside the transaction that ends
 * the sessions, delivered after it commits; key {@code (userId, at)}; seeing it twice is harmless.</p>
 *
 * @param userId the account
 * @param at     when
 */
public record SignInSessionsEnded(UUID userId, Instant at) {

    public SignInSessionsEnded {
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(at, "at");
    }
}
