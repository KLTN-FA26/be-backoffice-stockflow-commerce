package com.stockflow.fulfillment.internal.service;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * The Sales Manager approved or rejected a freight overrun request (VC-12; HOP-DONG-API §3.6). Published in the
 * decision's transaction; {@link FreightOverrunNotices} tells the dispatcher who asked after commit. A withdrawal
 * publishes nothing: whoever withdrew knows. Internal to fulfillment.
 *
 * @param outcome      APPROVED or REJECTED
 * @param decisionNote the reason of a rejection; the note of an approval, or null
 */
public record FreightOverrunReviewDecided(UUID reviewId, UUID loadId, String loadCode, String outcome,
                                          UUID requestedBy, UUID decidedBy, BigDecimal priceExclVat,
                                          String decisionNote) {

    public FreightOverrunReviewDecided {
        Objects.requireNonNull(reviewId, "reviewId");
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(requestedBy, "requestedBy");
    }
}
