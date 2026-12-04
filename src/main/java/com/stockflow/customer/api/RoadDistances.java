package com.stockflow.customer.api;

import com.stockflow.common.domain.GeoPoint;

import java.util.OptionalInt;

/**
 * The road distance between two points, from the map provider the customer module already speaks to for addresses
 * (Goong, kltn-docs 18 BR-13): a shipping fee is priced by it (pricing plan 2026-12-03 section 2.2). Here rather than in
 * the order module because one module holds the provider's key, client and failure rules; the order module keeps the
 * answers it was given.
 *
 * <p>Never throws for the provider: no key, a call that fails or times out, and a pair with no route all answer empty,
 * and the caller lets Sales choose a distance band by hand - a missing distance must never stop a quote.</p>
 */
public interface RoadDistances {

    /** The road distance in metres from {@code from} to {@code to}; empty when it could not be had. */
    OptionalInt metres(GeoPoint from, GeoPoint to);
}
