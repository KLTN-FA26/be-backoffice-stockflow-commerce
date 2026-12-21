package com.stockflow.identity.api;

import java.time.Instant;
import java.util.UUID;

/**
 * A reset link just issued. {@code token} is the secret the e-mail carries: never log it, persist it or return it
 * to an API caller - which is why {@link #toString()} leaves it out.
 */
public record PasswordResetLinkIssued(UUID linkId, UUID userId, String email, String fullName, String token,
                                      Instant expiresAt) {

    @Override
    public String toString() {
        return "PasswordResetLinkIssued[linkId=" + linkId + ", userId=" + userId + ", token=REDACTED, expiresAt="
                + expiresAt + "]";
    }
}
