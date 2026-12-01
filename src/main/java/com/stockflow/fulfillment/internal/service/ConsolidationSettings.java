package com.stockflow.fulfillment.internal.service;

import java.time.Instant;
import java.util.UUID;

/**
 * The consolidation switch (VC-13; HOP-DONG-API §1.11, §3.2 S4-S5): whether a new load plan may carry the goods of
 * several customers or several addresses. Load planning reads {@link #allowed()} when it creates a plan and snapshots
 * it on the plan; every later check of the plan reads the snapshot, never this, so switching applies to new plans only.
 */
public interface ConsolidationSettings {

    /**
     * The switch as it stands.
     *
     * @param updatedAt     when it last moved; null while it holds the seeded value
     * @param updatedBy     who moved it last; null while it holds the seeded value
     * @param updatedByName their name; null with {@code updatedBy}
     */
    record View(boolean consolidationAllowed, long version, Instant updatedAt, UUID updatedBy, String updatedByName) {
    }

    /** Whether a plan created now may combine customers or addresses; false by default. Read in the caller's transaction. */
    boolean allowed();

    /** The switch with its version and who moved it last. */
    View current();

    /**
     * Moves the switch, logged; a save that moves nothing writes nothing and answers it as it is.
     *
     * @param expectedVersion the version the screen read
     * @param note            why, optional (blank counts as none), at most 500 characters
     * @param actor           who switches it
     * @throws com.stockflow.common.error.BusinessException {@code OPTIMISTIC_LOCK} when someone switched it since
     *         {@code expectedVersion}; {@code VALIDATION_FAILED} for a note too long
     */
    View change(long expectedVersion, boolean consolidationAllowed, String note, UUID actor);
}
