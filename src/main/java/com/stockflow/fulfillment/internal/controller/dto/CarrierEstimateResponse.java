package com.stockflow.fulfillment.internal.controller.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The booking dialog's price table (kltn-docs 09 BR-30): the carrier's reference price for every vehicle type mapped in
 * the pickup's province, taken at {@code takenAt}. Never the customer's price; the planned row's {@code priceExclVat} is
 * what a booking through the API made now records and checks against the trip's budget (VC-11, VC-12).
 *
 * @param available false: no table; {@code reasonCode} / {@code reason} say why and who fixes it
 * @param reason    set with a table too: the carrier refused the call with every code (only the planned one could be
 *                  priced alone), or the planned vehicle type has no service code (the booking will be refused)
 * @param rows      the planned vehicle type's row has {@code planned = true}: it is the one booked
 * @param freight   the trip's budget and its reviews (HOP-DONG-API F3), for the dialog to tell before booking whether
 *                  the planned row's price needs the Sales Manager (VC-12); null when it could not be read
 */
public record CarrierEstimateResponse(Instant takenAt, boolean available, String reasonCode, String reason,
                                      UUID plannedVehicleTypeId, List<Row> rows, FreightBudgetResponse freight) {

    /**
     * @param distance as the carrier answers it - its unit is not documented
     * @param duration      as the carrier answers it - its unit is not documented
     * @param priceExclVat  {@code totalPrice − vatFee}: what a booking of this row records and checks (VC-11)
     * @param needsApproval booking at {@code priceExclVat} reaches the trip's budget plus the threshold (VC-12); an
     *                      approval of the load, carrier and budget may already cover it ({@code freight})
     */
    public record Row(UUID vehicleTypeId, String vehicleTypeCode, String vehicleTypeName, String serviceCode,
                      boolean planned, BigDecimal totalPrice, BigDecimal distanceFee, BigDecimal requestFee,
                      BigDecimal stopFee, BigDecimal vatFee, BigDecimal discount, BigDecimal distance,
                      BigDecimal duration, String refusalCode, String refusal, String refusalDetail,
                      BigDecimal priceExclVat, boolean needsApproval) { }
}
