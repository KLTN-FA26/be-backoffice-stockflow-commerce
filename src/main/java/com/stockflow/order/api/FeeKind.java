package com.stockflow.order.api;

/**
 * A fee line of a quote, an order and a contract (kltn-docs 14 BR-09, BR-17, BR-20; team plan 4B-3): no cartons, no
 * MOQ or tier, held nowhere and in no production order - an amount Sales enters, with its VAT.
 */
public enum FeeKind {
    /** The plate (printing die) of a SKU produced for the first time; one per such SKU (14 BR-17). */
    PLATE_FEE,
    /** What the customer pays for the delivery, as agreed; at most one (14 BR-20). */
    SHIPPING_FEE,
    /**
     * Pricing plan 2026-12-03 section 4: the surcharge per carton Sales put on a carton line, with the reason the
     * customer reads - surcharge x cartons, one per surcharged SKU, at the goods line's VAT (Luat 48/2024/QH15 art. 7.2:
     * a surcharge is part of the goods' taxable price). Derived from the lines, never typed.
     */
    CARTON_SURCHARGE;

    /** Whether the fee names the SKU it is for: a plate fee and a carton surcharge do, the shipping fee does not. */
    public boolean namesSku() {
        return this != SHIPPING_FEE;
    }
}
