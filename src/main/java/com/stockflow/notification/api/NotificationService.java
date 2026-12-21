package com.stockflow.notification.api;

import com.stockflow.common.api.PageResponse;

import java.util.UUID;

/**
 * Delivery visibility; only after-commit listeners perform transport. The purchase order's delivery control (prepare,
 * suppress, supersede, recover, statuses) went with purchasing (4A-8): the producer's messages of a production order
 * are its successor (4A-3).
 */
public interface NotificationService {

    /**
     * Every attempt to tell a production order's producer something (4A-3): that it was sent, that its sample was
     * approved, that it stopped - newest first, each named by its template code ({@code production_order_sent},
     * {@code production_order_sample_approved}, {@code production_order_stopped}). Empty until the first message was
     * attempted; a producer handed the slip by the coordinator has each message recorded as SKIPPED.
     */
    PageResponse<DeliveryAttemptSummary> productionOrderDeliveries(UUID productionOrderId, int page, int size);

    /**
     * The latest attempt of each kind of message to a production order's producer - one per {@code mailType} that was
     * attempted, whatever the number of attempts (no page cuts it off): what a screen reads to say whether the producer
     * got the order, the approved sample, the stop, or whether the system is still trying.
     */
    java.util.List<DeliveryAttemptSummary> productionOrderLatestDeliveries(UUID productionOrderId);

    /**
     * Sends a customer portal invitation now, outside any transaction. Call it after the invitation
     * has committed. Unlike a producer's mail this is not an event: the e-mail carries the only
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
