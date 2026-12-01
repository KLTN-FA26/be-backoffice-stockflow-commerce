package com.stockflow.fulfillment.internal.service;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * A dispatcher asked to book a trip at a price over its budget (VC-12; HOP-DONG-API §3.6). Published in the transaction
 * that kept the review; {@link FreightOverrunNotices} tells the approvers after commit, so a request rolled back tells
 * nobody. Internal to fulfillment: no other module listens.
 *
 * @param overrunPercent null for a trip budgeted at 0
 */
public record FreightOverrunReviewRequested(UUID reviewId, UUID loadId, String loadCode, UUID requestedBy,
                                            BigDecimal priceExclVat, BigDecimal overrunPercent) {

    public FreightOverrunReviewRequested {
        Objects.requireNonNull(reviewId, "reviewId");
        Objects.requireNonNull(loadId, "loadId");
        Objects.requireNonNull(requestedBy, "requestedBy");
    }
}
