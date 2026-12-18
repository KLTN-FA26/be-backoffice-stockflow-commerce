package com.stockflow.order.internal.domain;

/**
 * Where a {@link PricingRequest} stands (THIET-KE-BE §1.1; {@code ck_pricing_request_status}, the edges
 * {@code ordering.pricing_request_status_transition}).
 */
public enum PricingRequestStatus {
    /** Confirmed by Sales; the Production Coordinator chooses the warehouse and the producers. */
    AWAITING_ROUTE,
    /** Routed; the Accountant enters one unit cost per line, freight included. */
    AWAITING_COST,
    /** Costed; Sales may draw the quote. */
    COSTED,
    /** A quote was drawn from it; back to COSTED if that quote is cancelled before it was ever sent. */
    QUOTED,
    /** Sent back to Sales from routing or costing, with a reason; Sales revise or cancel it. */
    RETURNED,
    /** Cancelled by Sales. Final. */
    CANCELLED,
    /** A newer revision replaced it. Final. */
    SUPERSEDED;

    /** Whether nothing more happens to it. */
    public boolean ended() {
        return this == CANCELLED || this == SUPERSEDED;
    }
}
