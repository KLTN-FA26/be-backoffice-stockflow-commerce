package com.stockflow.order.api;

import java.util.UUID;

/**
 * A delivery failure case of a PARTIALLY_FULFILLED order whose goods that came back were released to be delivered
 * again (kltn-docs 17 §4.15 step 65, BR-29): what the order's next pick task is opened for ({@code redeliveryToPick}),
 * unless a task names the case already - which only fulfillment knows ({@code pick.redelivery_case_id}). P7c: or the
 * make-up delivery of a "Giao thiếu N thùng" card, {@code caseId} being the card's id ({@code pick.make_up_card_id}).
 */
public record ReleasedRedeliveryOfOrder(UUID orderId, UUID caseId, java.time.Instant releasedAt) {

    /** With no release time: every pick naming the case counts (see {@link RedeliveryToPick#releasedAt}). */
    public ReleasedRedeliveryOfOrder(UUID orderId, UUID caseId) {
        this(orderId, caseId, null);
    }
}
