package com.stockflow.payment.internal.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** A batch exception changes permission to leave, never the debt. History survives revocation. */
public record HandoverGrant(UUID id, UUID orderId, UUID batchId, String reason, UUID grantedBy, Instant grantedAt,
                            UUID revokedBy, Instant revokedAt) {
    public HandoverGrant {
        Objects.requireNonNull(id);
        Objects.requireNonNull(orderId);
        Objects.requireNonNull(batchId);
        Objects.requireNonNull(grantedBy);
        Objects.requireNonNull(grantedAt);
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw new IllegalArgumentException("A grant requires a reason of 1 to 500 characters");
        }
        if ((revokedBy == null) != (revokedAt == null) || revokedAt != null && revokedAt.isBefore(grantedAt)) {
            throw new IllegalArgumentException("A revocation requires its actor and a time at or after the grant");
        }
    }

    public HandoverGrant revoke(UUID by, Instant at) {
        if (revokedAt != null) throw new IllegalStateException("Grant already revoked");
        return new HandoverGrant(id, orderId, batchId, reason, grantedBy, grantedAt,
                Objects.requireNonNull(by), Objects.requireNonNull(at));
    }
}
