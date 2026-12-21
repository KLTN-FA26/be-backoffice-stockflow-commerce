package com.stockflow.catalog.api;

import com.stockflow.common.domain.Money;

import java.util.List;

/**
 * A price for one SKU, as tiers (kltn-docs 13 §4.2): the standard price of a variant of the catalogue (13 BR-04,
 * 2026-11-26), the one price the catalogue keeps since the customer's own prices went (B2.4). From {@code minQuantity}
 * cartons on each piece costs {@code unitPrice}. {@code moq} is the first tier's quantity.
 *
 * @param measure what {@code minQuantity} and {@code moq} count: {@code CARTON}, whole cartons of the SKU. Carried
 *                because a reader told "from 10,000" cannot otherwise tell cartons from pieces, and the same number
 *                means fifty times as much in one as in the other
 */
public record PriceSchedule(String sku, int moq, List<Tier> tiers, Measure measure) {

    public record Tier(int minQuantity, Money unitPrice) {
    }

    /** What a tier's quantity counts. */
    public enum Measure {
        /** Whole cartons of the SKU's carton unit. */
        CARTON
    }

    public PriceSchedule {
        tiers = List.copyOf(tiers);
    }
}
