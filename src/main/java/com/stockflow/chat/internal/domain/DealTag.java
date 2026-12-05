package com.stockflow.chat.internal.domain;

import java.util.UUID;

/**
 * What a message is about, for the thread's filter (chat by deal, option A of 2026-12-05): one deal - keyed by its
 * standard quote, or by an order of no quote ({@code order :: api} {@code SalesDeals}) - or the "design" topic, which is
 * no deal. Exactly one of the three; {@code ck_message_deal} states it again.
 *
 * @param quoteId the deal's standard quote, its key
 * @param orderId the deal's order, its key, when no standard quote became it
 * @param design  the design topic (the thread filter's design chip)
 */
public record DealTag(UUID quoteId, UUID orderId, boolean design) {

    /** The key a client names the design topic by: a deal's key is a UUID, so it cannot be one. */
    public static final String DESIGN_KEY = "DESIGN";

    public static final DealTag DESIGN = new DealTag(null, null, true);

    public DealTag {
        int set = (quoteId == null ? 0 : 1) + (orderId == null ? 0 : 1) + (design ? 1 : 0);
        if (set != 1) {
            throw new IllegalArgumentException("A message is about one deal or the design topic");
        }
    }

    public static DealTag ofQuote(UUID quoteId) {
        return new DealTag(quoteId, null, false);
    }

    public static DealTag ofOrder(UUID orderId) {
        return new DealTag(null, orderId, false);
    }

    /** A stored tag: null when none of the three is set. */
    public static DealTag of(UUID quoteId, UUID orderId, boolean design) {
        return quoteId == null && orderId == null && !design ? null : new DealTag(quoteId, orderId, design);
    }

    /** The deal's key - its quote's or its order's id - or null for the design topic. */
    public UUID dealKey() {
        return quoteId != null ? quoteId : orderId;
    }

    /** The key as the API names it: the deal key's text, or {@link #DESIGN_KEY}. */
    public String key() {
        return design ? DESIGN_KEY : dealKey().toString();
    }
}
