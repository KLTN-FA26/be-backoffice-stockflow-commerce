package com.stockflow.notification.api;



/** The messages sent now, outside any event: each carries the only copy of a secret, which an event would keep. */
public interface NotificationService {

    /**
     * Sends a customer portal invitation now, outside any transaction. Call it after the invitation
     * has committed. This is not an event: the e-mail carries the only
     * copy of the secret, and an event payload is persisted until it is processed. A failure is
     * thrown to the caller, who reports it and lets Sales resend - which issues a new secret.
     *
     * @throws RuntimeException when the mail provider (Resend, or the SMTP relay) refuses the message or cannot be
     *                          reached; the caller records the invitation as not delivered
     */
    void sendPortalInvitation(PortalInvitationMail mail);

    /**
     * Sends a password reset link now, outside any transaction; call it after the link has committed. Not an event,
     * for the reason the invitation is not: the e-mail carries the only copy of the secret.
     *
     * @throws RuntimeException when the mail provider refuses the message or cannot be reached
     */
    void sendPasswordReset(PasswordResetMail mail);

    /**
     * Mails the code a customer signs a contract with, now, outside any transaction (the code is a secret: an event
     * would keep it in {@code event_publication}). A failure is thrown to the caller, which discards the code it just
     * made and tells the customer to ask again.
     *
     * @throws RuntimeException when the mail provider refuses the message or cannot be reached
     */
    void sendContractSignOtp(ContractSignOtpMail mail);
}
