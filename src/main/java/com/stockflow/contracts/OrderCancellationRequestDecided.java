package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * A customer's cancellation request was decided (kltn-docs 17 §4.8; CHAT-HOP-DONG D11.1, F13): approved (the order
 * cancelled with it), rejected, or closed as expired when the order moved past the point where cancelling could be
 * decided. Published inside the order's transaction; ids and codes only, never the decision's note.
 *
 * @param outcome   {@code APPROVED}, {@code REJECTED} or {@code EXPIRED}
 * @param decidedBy who decided; null when it expired
 */
public record OrderCancellationRequestDecided(UUID requestId, UUID orderId, String orderNumber, UUID customerId,
                                              String outcome, UUID decidedBy, Instant decidedAt) {
}
