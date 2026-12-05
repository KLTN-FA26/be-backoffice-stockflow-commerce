package com.stockflow.support;

import com.stockflow.fulfillment.internal.domain.DispatchLoad;

import java.time.Instant;
import java.util.UUID;

/**
 * Books a {@link DispatchLoad} the way the service does, for tests: the waybill number is the system's (the domain asks
 * for it only when the load has none), so a test that wants a given number passes it here and the supplier hands it
 * over.
 */
public final class Bookings {

    /** A waybill number in the system's own layout, for a booking that names none. */
    public static final String SYSTEM_WAYBILL = "SFC-TST-261022-001-9";

    private Bookings() {
    }

    /** An entity manager whose waybill counter upsert answers these sequences, one per call, the last one again. */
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

    public static boolean book(DispatchLoad load, String plate, String driver, String phone, UUID by, Instant at) {
        return book(load, plate, driver, phone, SYSTEM_WAYBILL, by, at, null);
    }

    public static boolean book(DispatchLoad load, String plate, String driver, String phone, String waybill, UUID by,
                               Instant at) {
        return book(load, plate, driver, phone, waybill, by, at, null);
    }

    public static boolean book(DispatchLoad load, String plate, String driver, String phone, String waybill, UUID by,
                               Instant at, DispatchLoad.BookedPrice price) {
        return load.book(plate, driver, phone, null, by, at, price, () -> waybill == null ? SYSTEM_WAYBILL : waybill);
    }
}
