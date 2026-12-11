package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by the <b>fulfillment</b> module when a vehicle carrying goods of an order is signed for and leaves the
 * warehouse - once per vehicle and order (kltn-docs 09 §4.2 step 8; 17 BR-27; 00 §6 "Đơn đã bàn giao vận chuyển"). An
 * order on two vehicles hears twice, each with its own vehicle. The <b>notification</b> module tells the customer in
 * the portal's inbox, not by e-mail (E23).
 *
 * <p>What the customer is shown and nothing more: the trip code ({@code loadCode}), the plate and the driver's name
 * (kltn-docs 09 BR-24, §4.2 step 8; XR-2, 10/12/2026) - never the driver's phone. A trip of before names its waybill
 * number instead and no driver (decision NC-7, 04/12/2026). {@code carrierName} went with the carrier; the
 * publications still waiting were cut by V20270317000100. Consumers receive it in-process through {@code @ApplicationModuleListener}; see
 * {@code package-info.java} for the rules on changing this contract.</p>
 *
 * @param loadCode     the trip code (BR-24): {@code <company>-<warehouse>-<YYMMDD>-<seq>-<check digit>}, or the
 *                     {@code LD-...} code of a trip of before
 * @param waybillNo    history: the waybill number of a vehicle booked before XR-2; null on a trip assigned
 * @param vehiclePlate the plate on the signed manifest
 * @param driverName   the driver of the company assigned to the trip (XR-2); null on a trip of before, and on the
 *                     publications made before the field was added
 */
public record VehicleHandedOver(UUID eventId, UUID loadId, String loadCode, UUID warehouseId, UUID orderId,
                                String orderNumber, UUID customerId, String waybillNo,
                                String vehiclePlate, Instant handedOverAt, String driverName) {

    /** Without the driver: a trip of before, booked outside the system. */
    public VehicleHandedOver(UUID eventId, UUID loadId, String loadCode, UUID warehouseId, UUID orderId,
                             String orderNumber, UUID customerId, String waybillNo, String vehiclePlate,
                             Instant handedOverAt) {
        this(eventId, loadId, loadCode, warehouseId, orderId, orderNumber, customerId, waybillNo, vehiclePlate,
                handedOverAt, null);
    }
}
