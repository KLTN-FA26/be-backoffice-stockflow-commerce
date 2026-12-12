package com.stockflow.order.api;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * A delivery result the warehouse manager corrected, as fulfillment tells the order in its transaction (kltn-docs 09
 * §4.3 step 10, §5.1; 17 §5.1; E17; delivery round P6): what the shipment comes to now.
 *
 * @param outcome              DELIVERED, DELIVERED_WITH_EXCEPTIONS or DELIVERY_FAILED
 * @param receivedCartons      with DELIVERED_WITH_EXCEPTIONS: the cartons received per order line (every line the
 *                             shipment carried, 0 included); empty otherwise
 * @param receivedPackageCount with DELIVERED_WITH_EXCEPTIONS: the cartons received over the whole shipment (at least
 *                             one); 0 otherwise
 * @param failureReason        with DELIVERY_FAILED: why; null otherwise
 * @param failureNote          required with OTHER
 * @param deliveredAt          with a delivery: when it happened (the delivery the correction stands for, never the moment
 *                             of the correction when that is known); null for a failure
 * @param deliveredOn          with a delivery: its Vietnam day (the invoice date, 21 §4.1)
 * @param correctionId         fulfillment's correction row, named on {@code DeliveryOutcomeCorrected}
 * @param at                   when it was corrected; {@code by} by whom
 */
public record ShipmentOutcomeCorrection(UUID orderId, UUID shipmentId, OrderShipmentStatus outcome,
                                        Map<UUID, Integer> receivedCartons, int receivedPackageCount,
                                        DeliveryFailureReason failureReason, String failureNote, Instant deliveredAt,
                                        LocalDate deliveredOn, UUID correctionId, Instant at, UUID by) {

    public ShipmentOutcomeCorrection {
        Objects.requireNonNull(orderId, "orderId");
        Objects.requireNonNull(shipmentId, "shipmentId");
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(at, "at");
        receivedCartons = receivedCartons == null ? Map.of() : Map.copyOf(receivedCartons);
        if (outcome == OrderShipmentStatus.HANDED_OVER || outcome == OrderShipmentStatus.RETURNED) {
            throw new IllegalArgumentException("a correction comes to a delivery or a failure, not " + outcome);
        }
    }
}
