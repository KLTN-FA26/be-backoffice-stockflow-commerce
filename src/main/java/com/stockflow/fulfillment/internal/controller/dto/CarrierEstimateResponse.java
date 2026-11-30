package com.stockflow.fulfillment.internal.controller.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The booking dialog's price table (kltn-docs 09 BR-30): the carrier's reference price for every vehicle type mapped in
 * the pickup's province, taken at {@code takenAt}. A reference only - never the booking's or the customer's price.
 *
 * @param available false: no table; {@code reasonCode} / {@code reason} say why and who fixes it
 * @param reason    set with a table too: the carrier refused the call with every code (only the planned one could be
 *                  priced alone), or the planned vehicle type has no service code (the booking will be refused)
 * @param rows      the planned vehicle type's row has {@code planned = true}: it is the one booked
 */
public record CarrierEstimateResponse(Instant takenAt, boolean available, String reasonCode, String reason,
                                      UUID plannedVehicleTypeId, List<Row> rows) {

    /**
     * @param distance as the carrier answers it - its unit is not documented
     * @param duration as the carrier answers it - its unit is not documented
     */
    public record Row(UUID vehicleTypeId, String vehicleTypeCode, String vehicleTypeName, String serviceCode,
                      boolean planned, BigDecimal totalPrice, BigDecimal distanceFee, BigDecimal requestFee,
                      BigDecimal stopFee, BigDecimal vatFee, BigDecimal discount, BigDecimal distance,
                      BigDecimal duration, String refusalCode, String refusal, String refusalDetail) { }
}
