package com.stockflow.fulfillment.internal.controller.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A file of vehicle bookings, checked or imported (kltn-docs 09 §4.4 step 2-3, BR-25).
 *
 * @param importId    absent on a preview: nothing was written
 * @param rowsApplied on a preview, the lines that would apply now
 * @param uploadedByName the display name of {@code uploadedBy}; null on a preview (the caller's own file, nothing
 *                       written) or if unknown
 */
public record WaybillImportResponse(UUID importId, String fileName, UUID uploadedBy, Instant uploadedAt, int rowsTotal,
                                    int rowsApplied, int rowsRejected, List<Line> lines, String uploadedByName) {

    /**
     * One line of the file and what it comes to.
     *
     * @param outcome    NEW (the vehicle is booked), OVERWRITE (a booked vehicle's details are replaced: "sẽ ghi
     *                   đè"), SAME or ERROR
     * @param problem    why it is not applied: MISSING_FIELDS, INVALID_VEHICLE_DETAILS, INVALID_PRICE, LOAD_NOT_FOUND,
     *                   LOAD_OUT_OF_SCOPE, LOAD_REPEATED, LOAD_CANCELLED, LOAD_LEFT, LOAD_LOADING, PLAN_NOT_CONFIRMED,
     *                   OVERWRITE_NOT_CONFIRMED (and, only on imports of before 04/12/2026, INVALID_WAYBILL,
     *                   LOAD_NOT_BOOKED, DUPLICATE_IN_FILE, DUPLICATE_IN_CARRIER, WAYBILL_FROM_CARRIER_API)
     * @param waybillNo  the number the system made for the booking (an import's answer), or the one the load has; null
     *                   on a preview line of a vehicle not booked yet
     * @param agreedPrice the line's price as written
     */
    public record Line(int line, String loadCode, String waybillNo, String vehiclePlate, String driverName,
                       String driverPhone, String agreedPrice, UUID loadId, String outcome, String problem) {
    }

    /** One import in the list; {@code uploadedByName} is the display name of {@code uploadedBy}, null if unknown. */
    public record Row(UUID importId, String fileName, UUID uploadedBy, Instant uploadedAt, int rowsTotal,
                      int rowsApplied, int rowsRejected, String uploadedByName) {
    }
}
