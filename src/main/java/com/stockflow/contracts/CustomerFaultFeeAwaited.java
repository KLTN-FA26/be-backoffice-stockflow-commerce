package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * A fee of the customer's fault waits for the Accountant to enter it (owner decision 18/12/2026: there is no shipping fee
 * line, the unit price carries freight; only a redelivery for the customer's fault and an address change after signing
 * cost the customer extra, and the Accountant prices both). Published after Sales decided the redelivery, or changed
 * the address; notification tells Accounting after the commit.
 *
 * @param kind      which fee
 * @param subjectId the delivery failure case (REDELIVERY) or the address change (ADDRESS_CHANGE)
 * @param decisionId the case's decision whose fee is awaited (REDELIVERY); null for an address change
 */
public record CustomerFaultFeeAwaited(UUID eventId, Kind kind, UUID orderId, String orderNumber, UUID subjectId,
                                      UUID decisionId, Instant awaitedAt) {

    /** The two fees the Accountant enters. */
    public enum Kind { REDELIVERY, ADDRESS_CHANGE }
}
