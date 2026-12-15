package com.stockflow.order.internal.domain;

import java.util.List;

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

    /**
     * The causes a full set of a revision may carry when the base of its PARTIAL set was retired this way ("làm đủ
     * bộ", owner decision D3; LUONG-NGHIEP-VU 4.3): who pays follows why the base is gone. Worn out by printing - the
     * customer ({@link PlateSetCause#REMAKE_WORN}); damaged or lost by the workshop - the company
     * ({@link PlateSetCause#REMAKE_WORKSHOP}); another reason, or the parent SKU taken off sale, which the 4.3 table
     * does not name - the coordinator chooses, as for a remake of an OTHER retirement. A REPLACED base was made again,
     * and its PARTIAL sets adopted the remake: none. Stated again by {@code tg_plate_set_remake_base}.
     */
    public List<PlateSetCause> fullSetCauses() {
        return switch (this) {
            case WORN -> List.of(PlateSetCause.REMAKE_WORN);
            case DAMAGED_OR_LOST_BY_WORKSHOP -> List.of(PlateSetCause.REMAKE_WORKSHOP);
            case OTHER, SKU_RETIRED -> List.of(PlateSetCause.REMAKE_WORN, PlateSetCause.REMAKE_WORKSHOP);
            case REPLACED -> List.of();
        };
    }
}
