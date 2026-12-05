package com.stockflow.fulfillment.api;

import com.stockflow.common.api.PageResponse;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What the vehicles handed over in a period cost (owner decision 2026-12-05, "Chi trả" on the finance overview): the
 * price agreed with the vehicle at booking, before VAT ({@code dispatch_load.booked_price}, kltn-docs 09 decision
 * 02/12/2026: booked by hand, the agreed price recorded on the trip), of every load handed over in the period, by the
 * instant it was handed over ({@code dispatched_at}). A trip whose delivery failed still cost its price, so it counts;
 * a load cancelled before the handover never left, so it does not (a load is only cancelled while open,
 * {@code LoadStatus}). Reconciling the carrier's bill stays outside the system (09 BR-07).
 */
public interface VehicleCosts {

    /**
     * @param amount the agreed prices added up (a trip without a recorded price adds nothing)
     * @param trips  how many loads were handed over
     */
    record Totals(BigDecimal amount, long trips) {
    }

    /**
     * One load handed over.
     *
     * @param price    the agreed price before VAT; null for a load booked before prices were recorded
     * @param result   DELIVERED when every shipment on it was delivered, DELIVERY_FAILED when one failed or came
     *                 back, IN_TRANSIT otherwise
     * @param orderIds the orders on its manifest, each once
     */
    record Trip(UUID loadId, String code, Instant dispatchedAt, String vehiclePlate, String driverName,
                String driverPhone, BigDecimal price, String result, List<UUID> orderIds) {
    }

    /** The loads handed over from {@code from} (inclusive) to {@code to} (exclusive). */
    Totals totals(Instant from, Instant to);

    /** Those loads, the last handed over first. */
    PageResponse<Trip> trips(Instant from, Instant to, int page, int size);
}
