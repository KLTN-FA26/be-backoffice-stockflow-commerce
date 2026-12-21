package com.stockflow.order.internal.domain;

/**
 * What is stored of a plate set's state ({@code ck_plate_set_status}). EXPIRED is not one of them: it is worked out
 * when the set is read ({@link PlateSet#expired}).
 */
public enum PlateSetStatus {
    /** Its cost is known; no production order printed with it yet. */
    NOT_MADE,
    /** Made: the first production order printing with it went into production (or made for every run). */
    IN_USE,
    /** Worn, damaged or lost, replaced, or its SKUs ended. Terminal. */
    RETIRED
}
