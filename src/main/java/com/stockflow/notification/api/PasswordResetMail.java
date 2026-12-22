package com.stockflow.notification.api;

import java.time.Instant;

/**
 * One password reset e-mail. {@code resetUrl} carries the reset secret, so {@link #toString()} leaves it out and
 * nothing here may be persisted or logged.
 */
public record PasswordResetMail(String recipient, String contactName, String resetUrl, Instant expiresAt) {

    @Override
    public String toString() {
        return "PasswordResetMail[recipient=" + recipient + ", resetUrl=REDACTED, expiresAt=" + expiresAt + "]";
    }
}
