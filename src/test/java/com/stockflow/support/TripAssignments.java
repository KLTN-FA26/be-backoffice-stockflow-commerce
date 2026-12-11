package com.stockflow.support;

import com.stockflow.fulfillment.internal.domain.DispatchLoad;

import java.time.Instant;
import java.util.UUID;

/**
 * Assigns a {@link DispatchLoad} a vehicle and a driver the way the service does, for unit tests (XR-2): the crew is
 * made up - fresh ids, the plate and the driver's name given (a default when the test names none, since an assigned
 * trip always copies both). The arguments a booking took (a waybill number, a price) are gone with the booking; the
 * overloads that still name one ignore it, so a test reads as it did.
 */
public final class TripAssignments {

    /** The waybill number a trip of before carries in the tests that read one. */
    public static final String LEGACY_WAYBILL = "SFC-TST-261022-001-9";

    /** The plate copied when a test names none. */
    public static final String PLATE = "51C-000.00";
    /** The driver's name copied when a test names none. */
    public static final String DRIVER = "Tai xe";

    private TripAssignments() {
    }

    /** An entity manager whose trip code counter upsert answers these sequences, one per call, the last one again. */
    public static jakarta.persistence.EntityManager counterOf(Number... sequences) {
        var em = org.mockito.Mockito.mock(jakarta.persistence.EntityManager.class);
        var query = org.mockito.Mockito.mock(jakarta.persistence.Query.class);
        org.mockito.Mockito.when(em.createNativeQuery(org.mockito.ArgumentMatchers.anyString())).thenReturn(query);
        org.mockito.Mockito.when(query.setParameter(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any())).thenReturn(query);
        var stub = org.mockito.Mockito.when(query.getSingleResult());
        for (Number sequence : sequences) {
            stub = stub.thenReturn(sequence);
        }
        return em;
    }

    /** A made-up crew: new vehicle and driver ids, the plate and the name given (or the defaults). */
    public static DispatchLoad.Crew crew(String plate, String driver, String phone) {
        return new DispatchLoad.Crew(UUID.randomUUID(), plate == null ? PLATE : plate, UUID.randomUUID(),
                driver == null ? DRIVER : driver, phone);
    }

    public static boolean assign(DispatchLoad load, String plate, String driver, String phone, UUID by, Instant at) {
        return load.assign(crew(plate, driver, phone), null, by, at);
    }

    /** As {@link #assign(DispatchLoad, String, String, String, UUID, Instant)}; {@code ignoredWaybill} is history. */
    public static boolean assign(DispatchLoad load, String plate, String driver, String phone, String ignoredWaybill,
                                 UUID by, Instant at) {
        return assign(load, plate, driver, phone, by, at);
    }

    /**
     * A trip as one loaded by scanning before 04/12/2026 and booked outside the system before XR-2 left it: LOADING,
     * with the plate, driver and waybill number its booking recorded. Nothing makes one any more (the database refuses
     * moving into LOADING), so a test of what such a trip still does starts from this snapshot.
     */
    public static DispatchLoad loading(DispatchLoad planned, String plate, String driver, String waybill, UUID by,
                                       Instant at) {
        DispatchLoad.Snapshot s = planned.snapshot();
        return DispatchLoad.restore(new DispatchLoad.Snapshot(s.id(), s.code(), s.requestId(), s.warehouseId(),
                s.loadPlanVehicleId(), plate, driver, s.driverPhone(),
                com.stockflow.fulfillment.internal.domain.LoadStatus.LOADING, at, by, null, null, null, null, null,
                null, null, null, s.version(), s.members(), s.loaded(), at, by, null, null, null, s.unloads(), null,
                waybill, null, null, null, null));
    }
}
