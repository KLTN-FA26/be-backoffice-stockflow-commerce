package com.stockflow.order.internal.domain;

/** One line of a plate set's history ({@code ck_plate_set_change_action}). */
public enum PlateSetChangeAction {
    CREATED,
    COST_CORRECTED,
    MADE,
    EXTENDED,
    TRANSFERRED,
    RETIRED,
    SKU_ADDED,
    FEE_RECORDED,
    FEE_RELEASED,
    /** A PARTIAL set prints with its base's remake from now on (owner decision D3, V20270420002600). */
    BASE_ADOPTED
}
