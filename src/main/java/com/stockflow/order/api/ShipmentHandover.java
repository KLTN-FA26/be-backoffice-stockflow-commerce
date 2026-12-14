package com.stockflow.order.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Fulfillment handed a shipment of the order to the carrier (kltn-docs 09 §4.1 step 3, §4.2 step 5): which units of
 * which order lines it carries. A split order is handed over in several of these (decision G4-Q3).
 *
 * @param shipmentId    fulfillment's shipment id; a second call with the same id and the same lines changes nothing
 * @param lines         the units in it, each line at most once, every quantity above zero
 * @param handedOverAt  when the manifest was signed
 * @param handedOverBy  who signed it for the warehouse
 * @param carriage      what the customer may read of the shipment besides its status (G4-2a, 09 BR-05): its number,
 *                      parcels. Null from callers that do not know them
 * @param leavingWith   the units of the order's other shipments handed over in the same signature after this one, and
 *                      of those still waiting in the same load plan on its other vehicles (one shipment per vehicle,
 *                      BR-56: the plan carries them, checked by {@code recordGoodsLeft}) (PACK-PARTIAL): an order that
 *                      does not allow partial shipments lets this one go only when, with them, nothing of the order is
 *                      left behind. Empty when there are none
 * @param redeliveryCaseId the delivery failure case whose goods this shipment delivers again (WF-05 fix plan, section
 *                      2): its pick was a redelivery's. The order closes that case with the handover and records the
 *                      batch delivered again; null for any other shipment. P7c: or the "Giao thiếu N thùng"
 *                      card whose make-up delivery its pick picked ({@code pick.make_up_card_id}) - the order names
 *                      the shipment on the card and counts its units for the card's batch
 */
public record ShipmentHandover(UUID shipmentId, List<Line> lines, Instant handedOverAt, UUID handedOverBy,
                               Carriage carriage, List<Line> leavingWith, UUID redeliveryCaseId) {

    public ShipmentHandover {
        if (shipmentId == null || handedOverAt == null) {
            throw new IllegalArgumentException("A handover names its shipment and when it happened");
        }
        lines = lines == null ? List.of() : List.copyOf(lines);
        leavingWith = leavingWith == null ? List.of() : List.copyOf(leavingWith);
    }

    /** A shipment that delivers nothing again: the first delivery of its goods. */
    public ShipmentHandover(UUID shipmentId, List<Line> lines, Instant handedOverAt, UUID handedOverBy,
                            Carriage carriage, List<Line> leavingWith) {
        this(shipmentId, lines, handedOverAt, handedOverBy, carriage, leavingWith, null);
    }

    /** Without the other shipments leaving in the same signature (callers written before PACK-PARTIAL). */
    public ShipmentHandover(UUID shipmentId, List<Line> lines, Instant handedOverAt, UUID handedOverBy,
                            Carriage carriage) {
        this(shipmentId, lines, handedOverAt, handedOverBy, carriage, List.of());
    }

    /** Without the carriage (callers written before G4-2a). */
    public ShipmentHandover(UUID shipmentId, List<Line> lines, Instant handedOverAt, UUID handedOverBy) {
        this(shipmentId, lines, handedOverAt, handedOverBy, null);
    }

    /**
     * The shipment as the customer portal shows it (G4-2a): fixed at the handover, never anything internal.
     *
     * @param shipmentCode  fulfillment's shipment number, {@code <order number>-S<n>}
     * @param packageCount  its parcels, at least one
     */
    public record Carriage(String shipmentCode, int packageCount) {
    }

    public record Line(UUID orderLineId, int quantity) {
    }
}
