package com.stockflow.design.internal.domain;

/**
 * What the customer wants when a design they ask a quote for is already asked or quoted (flow audit 2026-12-03 §3.2):
 * nothing is overwritten unseen, so a second ask of the same design at other cartons is refused until they choose.
 */
public enum WhenAsked {
    /** The cartons asked now replace those on the open request of the same delivery address. */
    REPLACE,
    /** The cartons asked now are added to those on the open request of the same delivery address. */
    ADD,
    /**
     * A request of its own: allowed beside a live quote of the project (it becomes another quote), refused on the open
     * request of the same address, which is the one request of that project and address (decision 9.2).
     */
    SEPARATE
}
