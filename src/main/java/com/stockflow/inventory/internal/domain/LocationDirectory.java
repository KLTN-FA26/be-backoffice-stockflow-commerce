package com.stockflow.inventory.internal.domain;

/**
 * "May stock be put here?" — asked before stock is moved to a location, so a typo is a 404 and a
 * blocked bin is a 409, each with a real error code, rather than a foreign-key refusal from the
 * ledger insert or, worse, a move the ledger records into a place nobody may use (issue #67).
 *
 * <p>A port because the answer belongs to {@code warehouse}: a location's own status is narrowed by
 * its shelf's and its warehouse's (issue #18 D2), and only {@code warehouse :: api} computes that.</p>
 */
public interface LocationDirectory {

    /** What {@code warehouse} says about a location code, for a decision inventory makes. */
    enum LocationState {
        /** No location has this code. */
        UNKNOWN,
        /** It exists, but it, its shelf or its warehouse is BLOCKED, in MAINTENANCE or INACTIVE. */
        UNUSABLE,
        USABLE
    }

    LocationState stateOf(LocationId location);

    /**
     * Whether the location is a STAGING area (kltn-docs 07 §1, 20 §4.9): where cartons picked for an order that may not
     * leave yet wait, still held for it. Stock enters and leaves it only by picking (11 BR-09, 20 BR-20).
     */
    boolean isStagingArea(LocationId location);

    /**
     * The location codes of every STAGING area, whatever their status: the stock standing there is not available to
     * promise, held or not - a cancelled order's cartons stay out until they are put back (20 BR-20).
     */
    java.util.Set<String> stagingAreas();

    /**
     * The locations among {@code locations} a picker may take stock from now (pickable and usable), each with its
     * warehouse id. Allocation chooses bins from these only (SCRUM-152, module 06 BR-12).
     */
    java.util.Map<String, java.util.UUID> pickable(java.util.Collection<String> locations);

    /** The warehouse a location belongs to; empty for an unknown code. */
    java.util.Optional<java.util.UUID> warehouseOf(LocationId location);

    /**
     * Whether the location is a QUARANTINE area: where goods that may not be sold wait apart from good ones - returned
     * cartons and damaged ones (kltn-docs 20 §4.8).
     */
    boolean isQuarantineArea(LocationId location);

    /** Whether the location is a bin on a shelf, as opposed to a floor area: where goods are stored for picking. */
    boolean isBin(LocationId location);

    /**
     * Whether the location is an OVERFLOW area: where a carton no bin takes is put away instead, counting as put away
     * - AVAILABLE, promised and held at once (kltn-docs 05 BR-13). False unless an adapter says otherwise.
     */
    default boolean isOverflowArea(LocationId location) {
        return false;
    }

    /**
     * Whether the location is a DISPATCH area: where picked cartons are checked, labelled and loaded, and - since WF-05
     * redelivery (2026-12-02) - where a carrier's return for a reason Sales decide comes back to. Never pickable, so
     * stock there is in no promise and no allocation. False unless an adapter says otherwise.
     */
    default boolean isDispatchArea(LocationId location) {
        return false;
    }

    /**
     * Where a person stands on the warehouse map to reach each location; a location the map cannot place is absent.
     * {@link #walkingDistances}' stand-in when the warehouse has no map to walk.
     */
    java.util.Map<String, StockAllocator.Point> standPoints(java.util.Collection<String> locations);

    /**
     * How far a picker walks between the {@code locations} of the warehouse of {@code warehouseCode} (its prefix), for
     * the choice between cartons of one receipt day: round shelves and walls as the pick route walks them. Read once,
     * asked many times. This default measures |dx| + |dy| between {@link #standPoints}.
     */
    default StockAllocator.Distances walkingDistances(String warehouseCode, java.util.Collection<String> locations) {
        return StockAllocator.manhattan(standPoints(locations));
    }

    /**
     * The usable dispatch area of the warehouse of {@code warehouseCode} (its prefix), the first by code when it has
     * several: where an order's cartons go, so where the walk to them starts. Empty when it has none.
     */
    java.util.Optional<String> dispatchArea(String warehouseCode);

    /**
     * The usable QUARANTINE area of the warehouse of {@code warehouseCode} (its prefix), the first by code when it has
     * several: where goods nobody delivers again go (WF-05, team decision 2026-12-03). Empty when it has none.
     */
    default java.util.Optional<String> quarantineArea(String warehouseCode) {
        return java.util.Optional.empty();
    }
}
