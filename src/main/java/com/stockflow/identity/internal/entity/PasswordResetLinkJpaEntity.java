package com.stockflow.identity.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;
import java.util.UUID;

/** Row of {@code identity.password_reset_link}. Holds the token digest, never the token. */
@Entity
@Table(name = "password_reset_link", schema = "identity",
        uniqueConstraints = @UniqueConstraint(name = "uk_password_reset_link_digest", columnNames = "token_digest"))
public class PasswordResetLinkJpaEntity extends BaseEntity {

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "token_digest", nullable = false, updatable = false, length = 64, columnDefinition = "bpchar(64)")
    private String tokenDigest;

    @Column(name = "issued_at", nullable = false, updatable = false)
    private Instant issuedAt;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    @Column(name = "consumed_at")
    private Instant consumedAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    protected PasswordResetLinkJpaEntity() {
    }

    public PasswordResetLinkJpaEntity(UUID id, UUID userId, String tokenDigest, Instant issuedAt, Instant expiresAt) {
        super(id);
        this.userId = userId;
        this.tokenDigest = tokenDigest;
        this.issuedAt = issuedAt;
        this.expiresAt = expiresAt;
    }

    public void apply(Instant consumedAt, Instant revokedAt) {
        this.consumedAt = consumedAt;
        this.revokedAt = revokedAt;
    }

    public UUID getUserId() { return userId; }
    public String getTokenDigest() { return tokenDigest; }
    public Instant getIssuedAt() { return issuedAt; }
    public Instant getExpiresAt() { return expiresAt; }
    public Instant getConsumedAt() { return consumedAt; }
    public Instant getRevokedAt() { return revokedAt; }
}
