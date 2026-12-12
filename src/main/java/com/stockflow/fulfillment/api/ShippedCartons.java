package com.stockflow.fulfillment.api;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * A shipment and the cartons it carried (team plan 4D-2), with what of them may come back on a return receipt
 * (P7a, kltn-docs 03 §4.2, plan-giao P1a D5).
 *
 * @param status        the shipment's status (kltn-docs 09 §5): {@code DELIVERY_FAILED} when the driver could not
 *                      deliver it, {@code RETURNED} once its goods were received back, {@code DELIVERED_WITH_EXCEPTIONS}
 *                      when the customer kept some cartons and refused or missed others
 * @param failureReason why its delivery failed; null when none was recorded
 * @param cartons       every carton it carried, by LPN - what a return request against it may take back
 * @param refusedLpns   the cartons the customer refused, as the delivery's current carton outcomes say
 *                      ({@code fulfillment.shipment_carton_outcome}, not superseded); empty unless it was delivered
 *                      with exceptions
 */
public record ShippedCartons(UUID shipmentId, String code, UUID orderId, UUID warehouseId, String status,
                             String failureReason, List<ShippedCarton> cartons, Set<String> refusedLpns) {

    /** Every carton of a shipment whose delivery failed comes back as its own (03 §4.2, D5). */
    public static final String SOURCE_FAILED_SHIPMENT = "FAILED_SHIPMENT";
    /** Only the refused cartons of a delivery with exceptions come back; the rest stayed with the customer. */
    public static final String SOURCE_REFUSED_CARTON = "REFUSED_CARTON";

    public ShippedCartons {
        cartons = List.copyOf(cartons);
        refusedLpns = refusedLpns == null ? Set.of() : Set.copyOf(refusedLpns);
    }

    /** A shipment whose refused cartons are not asked for. */
    public ShippedCartons(UUID shipmentId, String code, UUID orderId, UUID warehouseId, String status,
                          String failureReason, List<ShippedCarton> cartons) {
        this(shipmentId, code, orderId, warehouseId, status, failureReason, cartons, Set.of());
    }

    /** A shipment whose failure reason is not asked for. */
    public ShippedCartons(UUID shipmentId, String code, UUID orderId, UUID warehouseId, String status,
                          List<ShippedCarton> cartons) {
        this(shipmentId, code, orderId, warehouseId, status, null, cartons, Set.of());
    }

    /** Whether its goods were received back already (09 §5: DELIVERY_FAILED → RETURNED at the return receipt). */
    public boolean returned() {
        return "RETURNED".equals(status);
    }

    /** Whether the driver could not deliver it and its goods are not received back yet. */
    public boolean failed() {
        return "DELIVERY_FAILED".equals(status);
    }

    /** Whether the customer kept part of it and refused part (09 §4.3 step 4). */
    public boolean deliveredWithExceptions() {
        return "DELIVERED_WITH_EXCEPTIONS".equals(status);
    }

    /**
     * Whether a return receipt may be opened against it (P7a, 03 §4.2): a failed shipment - or one received back
     * already, for the cartons of a later trip (WF-05 Q-11) - or a delivery with exceptions that has refused cartons.
     */
    public boolean receivable() {
        return failed() || returned() || (deliveredWithExceptions() && !refusedLpns.isEmpty());
    }

    /**
     * What its cartons come back as: {@link #SOURCE_REFUSED_CARTON} for a delivery with exceptions, else
     * {@link #SOURCE_FAILED_SHIPMENT}. Stated again by {@code check_return_receipt_carton}.
     */
    public String cartonSource() {
        return deliveredWithExceptions() ? SOURCE_REFUSED_CARTON : SOURCE_FAILED_SHIPMENT;
    }

    /**
     * The cartons a return receipt against it takes back: every one of a failed shipment, only the refused ones of a
     * delivery with exceptions - a received carton is the customer's and comes back, if ever, on a return request.
     */
    public List<ShippedCarton> comingBack() {
        if (!deliveredWithExceptions()) {
            return cartons;
        }
        return cartons.stream().filter(c -> c.lpn() != null && refusedLpns.contains(c.lpn().strip()
                .toUpperCase(java.util.Locale.ROOT))).toList();
    }
}
