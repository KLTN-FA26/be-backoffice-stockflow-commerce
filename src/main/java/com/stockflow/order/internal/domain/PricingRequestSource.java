package com.stockflow.order.internal.domain;

/**
 * Why a {@link PricingRequest} was confirmed ({@code ck_pricing_request_source}: what each names).
 */
public enum PricingRequestSource {
    /** A customer's design request ({@code source_quote_request_id}), answered by the request. */
    QUOTE_REQUEST,
    /** Sales price the customer's SKUs again, from nothing in particular. */
    REORDER,
    /** A quote or an order drawn up again (exactly one of {@code requoted_from_quote_id} / {@code _order_id}). */
    REQUOTE,
    /** A revision that absorbed another design request of the customer ({@code source_quote_request_id} the merged one). */
    MERGE,
    /** The added or changed lines of an order that may still be amended ({@code amends_order_id}). */
    SUPPLEMENT
}
