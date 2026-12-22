package com.stockflow.identity.api;

import java.util.Optional;
import java.util.UUID;

/**
 * Self-service password reset for storefront customer accounts: the link is issued here, the e-mail is the caller's
 * (identity sends no mail; {@code notification} depends on identity, so identity cannot call it).
 *
 * <p>Only an account that signs in to the storefront and nothing else - holding the CUSTOMER role alone - that is
 * ACTIVE and already has a password gets a link. Staff reset through an administrator, an invited contact activates
 * from the invitation, a locked or disabled account was stopped by someone on purpose. Every one of those is answered
 * exactly as an unknown address is: with nothing.</p>
 */
public interface CustomerPasswordResets {

    /**
     * A new reset link for the account signing in with {@code email}, replacing any open one; empty when there is no
     * such eligible account, or a link was sent to it moments ago (the cooldown). Joins the caller's transaction: the
     * link exists once that commits, and the mail must follow the commit.
     */
    Optional<PasswordResetLinkIssued> issue(String email);

    /**
     * Sets the password named by a reset link and consumes the link. Ends every sign-in session of the account and
     * the credentials issued with it elsewhere. A weak password is refused without consuming the link.
     *
     * @return the account whose password was reset
     * @throws com.stockflow.common.error.BusinessException {@code PASSWORD_RESET_INVALID} for every unusable link
     *         alike; {@code VALIDATION_FAILED} for a password the policy refuses
     */
    UUID reset(String token, String newPassword);
}
