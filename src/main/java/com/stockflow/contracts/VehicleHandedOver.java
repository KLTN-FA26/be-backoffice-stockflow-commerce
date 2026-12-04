package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by the <b>fulfillment</b> module when a vehicle carrying goods of an order is signed for and leaves the
 * warehouse - once per vehicle and order (kltn-docs 09 §4.2 step 8; 17 BR-27; 00 §6 "Đơn đã bàn giao vận chuyển"). An
 * order on two vehicles hears twice, each with its own vehicle. The <b>notification</b> module tells the customer in
 * the portal's inbox, not by e-mail (E23).
 *
 * <p>What the customer is shown and nothing more: the waybill number and the plate (decision NC-7, 04/12/2026: no
 * carrier is named any more). Never the driver's name or phone. {@code carrierName} went with the carrier; the
 * publications still waiting were cut by V20270312000200. Consumers receive it in-process through {@code @ApplicationModuleListener}; see
 * {@code package-info.java} for the rules on changing this contract.</p>
 *
 * @param waybillNo    the waybill number of the vehicle, made by the system when it was booked
 * @param vehiclePlate the plate on the signed manifest
 */
public record VehicleHandedOver(UUID eventId, UUID loadId, String loadCode, UUID warehouseId, UUID orderId,
                                String orderNumber, UUID customerId, String waybillNo,
                                String vehiclePlate, Instant handedOverAt) {
}
