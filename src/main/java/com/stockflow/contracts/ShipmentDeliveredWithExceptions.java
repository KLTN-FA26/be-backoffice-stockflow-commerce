package com.stockflow.contracts;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Published by the <b>order</b> module when a shipment is recorded DELIVERED_WITH_EXCEPTIONS (kltn-docs 09 §4.3 step
 * 4, BR-46; delivery round P5): the customer took some cartons and refused or missed others. Per order line, the cartons
 * received, refused (by criterion: WET, TORN, CRUSHED, WRONG_ITEM) and missing.
 *
 * <p>Who acts on it comes after P5, on the same merge: the draft invoice by the cartons received (invoicing, P6), the
 * "Giao thiếu N thùng" card (order / chat, P7), the after-delivery installment split by value (payment, P8). Until then
 * invoicing and payment hear it and deliberately do nothing - no amount is guessed. Unlike {@link OrderDelivered} it
 * says nothing of money: the order is not delivered in full while cartons are short (17 §5.1).</p>
 *
 * @param eventId         unique per publication
 * @param deliveryBatchId the delivery batch the shipment carried; null for a shipment of before batches
 * @param deliveredOn     the Vietnam day the delivery was recorded - the invoice date (21 §4.1)
 * @param receivedCartons the cartons the customer took, over the whole shipment ({@code refusedCartons},
 *                        {@code missingCartons} likewise); a carton whose order line is unknown counts here only
 * @param lines           per order line
 *
 * Consumers receive it in-process through {@code @ApplicationModuleListener}. See {@code package-info.java} for the
 * rules on changing this contract.
 */
public record ShipmentDeliveredWithExceptions(
        UUID eventId,
        UUID orderId,
        String orderNumber,
        UUID customerId,
        UUID shipmentId,
        String shipmentCode,
        UUID deliveryBatchId,
        LocalDate deliveredOn,
        int receivedCartons,
        int refusedCartons,
        int missingCartons,
        List<Line> lines,
        UUID recordedBy,
        Instant occurredAt
) {

    public ShipmentDeliveredWithExceptions {
        lines = lines == null ? List.of() : List.copyOf(lines);
    }

    /**
     * One order line of the shipment.
     *
     * @param refusedByCriterion the refused cartons per criterion (WET, TORN, CRUSHED, WRONG_ITEM)
     */
    public record Line(UUID orderLineId, String sku, int receivedCartons, int refusedCartons, int missingCartons,
                       Map<String, Integer> refusedByCriterion) {

        public Line {
            refusedByCriterion = refusedByCriterion == null ? Map.of() : Map.copyOf(refusedByCriterion);
        }
    }
}
