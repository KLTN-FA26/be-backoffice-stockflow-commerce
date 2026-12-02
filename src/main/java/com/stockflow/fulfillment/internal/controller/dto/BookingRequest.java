package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * A load plan's vehicle booked with a carrier outside the system and declared here (kltn-docs 09 §4.2 step 6,
 * SCRUM-392; decision 2026-12-02: every carrier is declared by hand). The plate, the driver and the carrier's waybill
 * number may be known now or only later; the waybill number is required before the handover.
 *
 * @param carrierId    a declared, active carrier
 * @param vehiclePlate the booked vehicle's plate, if known
 * @param waybillNo    the carrier's waybill number, if it gave one (3-2); left out, the number the load has is kept
 *                     while the carrier stays the same
 * @param agreedPrice  the price agreed with the carrier, whole VND excluding VAT (VC-11, O-8) - required, 400
 *                     VALIDATION_FAILED without it
 */
public record BookingRequest(@NotNull UUID carrierId,
                             @Size(max = 20) String vehiclePlate,
                             @Size(max = 120) String driverName,
                             @Size(max = 32) String driverPhone,
                             @Size(max = 64) String waybillNo,
                             @DecimalMin("0") @Digits(integer = 13, fraction = 0) java.math.BigDecimal agreedPrice) {
}
