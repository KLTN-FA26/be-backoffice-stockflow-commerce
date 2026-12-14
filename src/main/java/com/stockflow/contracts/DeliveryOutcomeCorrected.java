package com.stockflow.contracts;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Published by the <b>order</b> module when the warehouse manager corrects a shipment's delivery result (kltn-docs 09
 * §4.3 step 10, §5.1; E17; delivery round P6): between DELIVERED, DELIVERED_WITH_EXCEPTIONS and DELIVERY_FAILED, or the
 * cartons of a delivery with exceptions corrected. Before and after: the shipment's status and the cartons the customer
 * received per order line - a delivery counts every carton the shipment carried, a failure none.
 *
 * <p>Who acts on it: invoicing (P6) - the draft drawn up again, the difference adjusted up or down, a failure reduced
 * in full; the shortfall card, the reduction and the make-up delivery (P7); the installment split (P8, which only
 * logs it until then). Unlike {@link ShipmentStatusChanged} it is published in the order's transaction, beside the
 * order's own change, so the order and what follows it never disagree.</p>
 *
 * @param eventId         unique per publication
 * @param correctionId    fulfillment's {@code delivery_outcome_correction} row; null for a correction made through
 *                        {@code OrderService.correctShipmentToFailed} by a caller that keeps none
 * @param deliveryBatchId the delivery batch the shipment carried; null for a shipment of before batches
 * @param deliveredOn     the Vietnam day of the delivery after the correction (the invoice date, 21 §4.1); null when it
 *                        failed
 * @param previousStatus  an {@code OrderShipmentStatus} name: DELIVERED, DELIVERED_WITH_EXCEPTIONS or DELIVERY_FAILED
 * @param status          the same, after
 * @param receivedBefore  the cartons received over the whole shipment before; {@code receivedAfter} after
 * @param linesBefore     the cartons received per order line before; {@code linesAfter} after - every line the shipment
 *                        carried, 0 included
 */
public record DeliveryOutcomeCorrected(
        UUID eventId,
        UUID correctionId,
        UUID orderId,
        String orderNumber,
        UUID customerId,
        UUID shipmentId,
        String shipmentCode,
        UUID deliveryBatchId,
        LocalDate deliveredOn,
        String previousStatus,
        String status,
        int receivedBefore,
        int receivedAfter,
        List<Line> linesBefore,
        List<Line> linesAfter,
        UUID recordedBy,
        Instant occurredAt
) {

    public DeliveryOutcomeCorrected {
        linesBefore = linesBefore == null ? List.of() : List.copyOf(linesBefore);
        linesAfter = linesAfter == null ? List.of() : List.copyOf(linesAfter);
    }

    /** Whether the cartons received changed (a correction between two failures of reason never does). */
    public boolean receivedChanged() {
        return receivedBefore != receivedAfter || !linesBefore.equals(linesAfter);
    }

    /** One order line of the shipment: the cartons of it the customer received. */
    public record Line(UUID orderLineId, int receivedCartons) { }
}
