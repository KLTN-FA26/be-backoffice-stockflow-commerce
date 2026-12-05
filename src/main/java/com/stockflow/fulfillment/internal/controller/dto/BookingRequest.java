package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * A load plan's vehicle booked outside the system and recorded here (kltn-docs 09 §4.2 step 6, SCRUM-392; decisions
 * 2026-12-02 and NC-1, 04/12/2026): no carrier is named. The waybill number is not in the request: the system makes it
 * when the vehicle is booked and it is never typed.
 *
 * @param vehiclePlate the booked vehicle's plate - required
 * @param driverName   the driver - required
 * @param driverPhone  the driver's phone - required
 * @param agreedPrice  the price agreed for the vehicle, whole VND excluding VAT (VC-11, O-8) - required, 400
 *                     VALIDATION_FAILED without it
 * @param note         optional, kept with the booking
 */
public record BookingRequest(@NotBlank @Size(max = 20) String vehiclePlate,
                             @NotBlank @Size(max = 120) String driverName,
                             @NotBlank @Size(max = 32) String driverPhone,
                             @NotNull @DecimalMin("0") @Digits(integer = 13, fraction = 0)
                             java.math.BigDecimal agreedPrice,
                             @Size(max = 500) String note) {
}
