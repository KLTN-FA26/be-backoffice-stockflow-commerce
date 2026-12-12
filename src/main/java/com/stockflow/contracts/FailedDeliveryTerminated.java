package com.stockflow.contracts;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Sales terminated what a failed delivery left undelivered (P7a; kltn-docs 17 §4.15 step 64 (5), GT-7): the rest of the
 * order is closed as a closure of the rest closes it, in the order's transaction. What the money does - the
 * cancellation fee taken from what was paid, the rest refundable or kept as a credit - is payment's (P8), from this
 * fact: published after the closure, inside the transaction.
 *
 * @param basis              {@code AGREED} or {@code NOTICE}
 * @param cancellationFee    what Sales entered, 0 or more; null when none was entered
 * @param cancellationFeeBearer who bears it, as Sales wrote it; null with no fee
 * @param nothingDelivered   whether the order ends with nothing of it delivered (it goes RETURNED)
 */
public record FailedDeliveryTerminated(UUID eventId, UUID caseId, UUID decisionId, UUID orderId, String orderNumber,
                                       UUID customerId, String basis, BigDecimal cancellationFee,
                                       String cancellationFeeBearer, boolean nothingDelivered, UUID decidedBy,
                                       Instant decidedAt) {
}
