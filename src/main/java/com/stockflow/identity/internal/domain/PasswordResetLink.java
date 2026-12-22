package com.stockflow.identity.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/**
 * One password reset e-mail a storefront customer asked for.
 *
 * <p>It ends exactly one way: <b>consumed</b> by the reset, or <b>revoked</b> when the customer asks again and a newer
 * link is sent - so only the latest e-mail works. Only the digest of the token is kept. The same rules are CHECK
 * constraints on {@code identity.password_reset_link}, and "one open link per account" is its partial unique index.
 * Unlike an invitation it carries no issuer (the customer asked) and no delivery outcome: nobody is shown whether the
 * mail went out, because saying so would tell a stranger the account exists.</p>
 */
public final class PasswordResetLink {

    /** The database refuses anything longer ({@code ck_password_reset_link_lifetime}). */
    public static final Duration MAX_LIFETIME = Duration.ofDays(1);

    private final UUID id;
    private final UUID userId;
    private final String tokenDigest;
    private final Instant issuedAt;
    private final Instant expiresAt;
    private Instant consumedAt;
    private Instant revokedAt;
    private final long version;

    public PasswordResetLink(UUID id, UUID userId, String tokenDigest, Instant issuedAt, Instant expiresAt,
                             Instant consumedAt, Instant revokedAt, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.userId = Objects.requireNonNull(userId, "userId");
        if (tokenDigest == null || !tokenDigest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("A SHA-256 token digest is required");
        }
        if (issuedAt == null || expiresAt == null || !expiresAt.isAfter(issuedAt)
                || expiresAt.isAfter(issuedAt.plus(MAX_LIFETIME))) {
            throw new IllegalArgumentException("expiresAt must be after issuedAt and at most a day later");
        }
        if (consumedAt != null && revokedAt != null) {
            throw new IllegalArgumentException("A reset link is either consumed or revoked");
        }
        this.tokenDigest = tokenDigest;
        this.issuedAt = issuedAt;
        this.expiresAt = expiresAt;
        this.consumedAt = consumedAt;
        this.revokedAt = revokedAt;
        this.version = version;
    }

    public static PasswordResetLink issue(UUID id, AccountLinkToken token, Instant now, Duration lifetime) {
        Objects.requireNonNull(token, "token");
        if (lifetime == null || lifetime.compareTo(Duration.ofMinutes(1)) < 0 || lifetime.compareTo(MAX_LIFETIME) > 0) {
            throw new IllegalArgumentException("A reset link lives between a minute and a day");
        }
        Instant issued = now.truncatedTo(ChronoUnit.SECONDS);
        return new PasswordResetLink(id, token.userId(), token.digest(), issued, issued.plus(lifetime), null, null, 0L);
    }

    public boolean isOpen() {
        return consumedAt == null && revokedAt == null;
    }

    /**
     * Sent less than {@code cooldown} ago and still open: a request now sends nothing new, so one person pressing
     * "send again" cannot flood an inbox - and the caller is told nothing different.
     */
    public boolean coolingDown(Instant now, Duration cooldown) {
        return isOpen() && now.isBefore(expiresAt) && now.isBefore(issuedAt.plus(cooldown));
    }

    /** Open, within its lifetime (the expiry instant is already too late), and this token. Constant time. */
    public boolean redeemableBy(AccountLinkToken token, Instant now) {
        return isOpen() && token.userId().equals(userId) && !now.isBefore(issuedAt) && now.isBefore(expiresAt)
                && MessageDigest.isEqual(tokenDigest.getBytes(StandardCharsets.US_ASCII),
                        token.digest().getBytes(StandardCharsets.US_ASCII));
    }

    /** @throws BusinessException {@code PASSWORD_RESET_INVALID}, alike for every reason */
    public void consume(AccountLinkToken token, Instant now) {
        if (!redeemableBy(token, now)) throw new BusinessException(ErrorCode.PASSWORD_RESET_INVALID);
        consumedAt = now;
    }

    /** Replaced by a newer link, or ended because the password changed some other way. */
    public void revoke(Instant now) {
        if (!isOpen()) throw new IllegalStateException("Only an open reset link can be revoked");
        revokedAt = now.isBefore(issuedAt) ? issuedAt : now;
    }

    public UUID id() { return id; }
    public UUID userId() { return userId; }
    public String tokenDigest() { return tokenDigest; }
    public Instant issuedAt() { return issuedAt; }
    public Instant expiresAt() { return expiresAt; }
    public Instant consumedAt() { return consumedAt; }
    public Instant revokedAt() { return revokedAt; }
    public long version() { return version; }

    @Override
    public String toString() {
        return "PasswordResetLink[id=" + id + ", userId=" + userId + ", issuedAt=" + issuedAt
                + ", expiresAt=" + expiresAt + "]";
    }
}
