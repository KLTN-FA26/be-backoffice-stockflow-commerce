package com.stockflow.order.internal.domain;

/** Why a plate set was made ({@code ck_plate_set_cause}). */
public enum PlateSetCause {
    /** A new design's plates, chosen at its approval. */
    NEW_DESIGN,
    /** A revision's plates made again in part; the rest are the parent's set ({@code based_on_set_id}). */
    PARTIAL,
    /** A method whose plates are made for every run: the cost is that of every run. */
    PER_RUN,
    /** The kept set expired (unused too long, or printed past its life). */
    REMAKE_EXPIRED,
    /** The set was worn out by printing. */
    REMAKE_WORN,
    /** The workshop damaged or lost the set: the company bears it. */
    REMAKE_WORKSHOP,
    /**
     * Made again at another warehouse than the one keeping the set: the company bears it. The name is from when a
     * producer kept it; rows store it.
     */
    REMAKE_PRODUCER,
    /** Written by V20270420000800 for a SKU approved before plate sets existed. */
    BACKFILL;

    /** A remake of an earlier set, which it names. */
    public boolean remake() {
        return name().startsWith("REMAKE_");
    }

    /** Whether the company always bears a set made for this cause ({@code ck_plate_set_company_borne}). */
    public boolean alwaysCompanyBorne() {
        return this == REMAKE_WORKSHOP || this == REMAKE_PRODUCER;
    }
}
