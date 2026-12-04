package com.stockflow.fulfillment.internal.controller.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * A shipment in the back office (G4-2a, kltn-docs 09 §5).
 *
 * @param taskId         the fulfillment task its cartons were checked and labelled in
 * @param carrierId      the carrier it was handed to (its vehicle's booking); absent before the handover
 * @param carrierName the carrier it was handed to, else the one booked on its live load (VEHICLE_BOOKED or later,
 *                    not cancelled) while it waits for dispatch; null when neither
 * @param carrierCode that carrier's code, same rule
 * @param loadId         the open or dispatched load it is on; null when on none
 * @param wholeOrderHandover handed over before loads existed (no manifest names it)
 * @param loadPlanId     the live load plan holding its parcels; absent when it is in none
 * @param loadPlanCode   that plan's code
 */
public record ShipmentRowResponse(UUID shipmentId, String code, UUID orderId, String orderNumber, UUID taskId,
                                  UUID warehouseId, String status, int packageCount, UUID carrierId,
                                  String carrierName, String carrierCode, UUID loadId, String loadCode, boolean partial,
                                  Instant readyAt, Instant handedOverAt, Instant outcomeAt, String failureReason,
                                  boolean wholeOrderHandover, long version,
                                  UUID loadPlanId, String loadPlanCode) {
}
