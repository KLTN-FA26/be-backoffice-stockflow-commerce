package com.stockflow.fulfillment.internal.domain;

/**
 * Lifecycle of a {@link DispatchLoad}, a trip: one load plan's vehicle (kltn-docs 09 §5.2; XR-2, 10/12/2026). Mapped
 * {@code EnumType.STRING}. Loads of the parcel shipping that was removed (V20261108000400) are only ever DISPATCHED or
 * CANCELLED.
 *
 * <pre>
 *   PLANNED ─vehicle and driver of the company assigned─▶ ASSIGNED ─documents printed, ticked and confirmed─▶ DISPATCHED
 *   ASSIGNED ─unassigned (a reason)─▶ PLANNED
 *   DISPATCHED ─"Về kho": the RETURNED milestone, every shipment with its outcome (BR-55)─▶ COMPLETED (final)
 *   any open status ─▶ CANCELLED (plan reopened or cancelled, nothing left on it: its parcels go back untouched)
 *   VEHICLE_BOOKED, LOADING: history (V20270329000100 refuses moving into them). A LOADING trip of before is still
 *             handed over by its documents; a booked one was planned again by that migration.
 * </pre>
 */
public enum LoadStatus {
    PLANNED,
    /** A vehicle and a driver of the company are on the trip (09 BR-49); its documents are printed in this status. */
    ASSIGNED,
    /** History: a vehicle booked outside the system before XR-2. */
    VEHICLE_BOOKED,
    /** History: a vehicle being scanned before 04/12/2026, still handed over by its documents. */
    LOADING,
    DISPATCHED,
    /**
     * Back at the warehouse with every shipment's outcome (09 BR-55, "Về kho"): the driver's RETURNED milestone, or the
     * warehouse manager's on the driver's behalf (GT-16). Final; the vehicle and the driver are free again.
     */
    COMPLETED,
    CANCELLED;

    /** Its plan may still change what it carries, and parcels may be scanned on or off. */
    public boolean isOpen() {
        return this == PLANNED || this == ASSIGNED || this == VEHICLE_BOOKED || this == LOADING;
    }

    /**
     * The vehicle left with its goods (handed over): out on its journey (DISPATCHED) or back (COMPLETED). Every reader
     * that once asked "DISPATCHED?" to mean "it left" asks this.
     */
    public boolean hasLeft() {
        return this == DISPATCHED || this == COMPLETED;
    }

    /**
     * The trip holds its vehicle and driver (09 BR-49, owner decision q3): from the assignment until it is back
     * (COMPLETED), cancelled or unassigned - {@code uk_dispatch_load_*_on_trip} say the same.
     */
    public boolean holdsVehicleAndDriver() {
        return this == ASSIGNED || this == DISPATCHED;
    }
}
