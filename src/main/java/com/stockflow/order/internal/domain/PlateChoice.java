package com.stockflow.order.internal.domain;

/**
 * What the Production Coordinator chooses for a design's plates at its approval (KE-HOACH 3.11.4; LUONG-NGHIEP-VU
 * 4.1). The system never decides whether plates can be reused; it only offers what may be chosen.
 */
public enum PlateChoice {
    /** New plates, at a cost above 0: a NOT_MADE set of cause NEW_DESIGN. Always offered for a kept method. */
    NEW,
    /** The parent SKU's set, at no cost: the revision's SKU joins it. Only while that set can still be used. */
    REUSE_PARENT,
    /** Part of the plates made again, at a cost above 0; the rest are the parent's set, which must be in use. */
    PARTIAL,
    /** The only choice for a method whose plates are made for every run: the cost of every run, above 0. */
    PER_RUN
}
