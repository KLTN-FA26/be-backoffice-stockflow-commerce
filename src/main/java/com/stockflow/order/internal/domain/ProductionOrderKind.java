package com.stockflow.order.internal.domain;

/**
 * What a production order is drawn up for (kltn-docs 17 §4.3 step 6, §4.13; {@code ck_production_order_kind}).
 */
public enum ProductionOrderKind {

    /** What a delivery batch lacks after the stock held for it (17 BR-05). */
    STANDARD,

    /** Cartons of another production order's goods written off as damaged after they were received (17 BR-31). */
    REPLACEMENT,

    /**
     * P7c (owner 12/12/2026; 17 §4.13 step 54a): the cartons a "Giao thiếu N thùng" card's make-up delivery lacks at
     * its warehouse - for the card's batch, no write-off needed; one live per card.
     */
    MAKE_UP
}
