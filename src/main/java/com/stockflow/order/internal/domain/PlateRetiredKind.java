package com.stockflow.order.internal.domain;

/** Why a plate set was retired ({@code ck_plate_set_retired}). */
public enum PlateRetiredKind {
    /** Worn out by printing; the coordinator says why. */
    WORN,
    /** The workshop damaged or lost it; the coordinator says why. A remake of it is borne by the company. */
    DAMAGED_OR_LOST_BY_WORKSHOP,
    /** Any other reason the coordinator gives. */
    OTHER,
    /** The system: an expired set was made again. */
    REPLACED,
    /** The system: no SKU printing with it is still sold. */
    SKU_RETIRED;

    /** Whether the coordinator chooses it (with a reason), rather than the system. */
    public boolean byPerson() {
        return this == WORN || this == DAMAGED_OR_LOST_BY_WORKSHOP || this == OTHER;
    }
}
