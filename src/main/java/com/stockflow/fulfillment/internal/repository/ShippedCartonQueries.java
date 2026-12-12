package com.stockflow.fulfillment.internal.repository;

import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Which cartons left on which shipment (team plan 4D-2), read straight from the pick and the packing records.
 *
 * <p>The shipping carton is the LPN carton itself (team plan 4C-6, kltn-docs 08 BR-02): a shipment carried the
 * cartons its {@code fulfillment.package} rows name, LABELED on it, each the carton its pick line took whole.</p>
 */
@Component
public class ShippedCartonQueries {

    /** One carton as the pick recorded it, with the dispatch area its task brought it to (null when none). */
    public record Row(String lpn, String sku, String lotNumber, int quantity, String dispatchLocationCode) {
    }

    /** A shipment's own facts. */
    public record Shipment(UUID id, String code, UUID orderId, UUID warehouseId, String status, String failureReason) {
    }

    private final EntityManager entityManager;

    ShippedCartonQueries(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    public Optional<Shipment> shipment(UUID shipmentId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT id, code, order_id, warehouse_id, CAST(status AS text), failure_reason
                          FROM fulfillment.shipment WHERE id = :id""")
                .setParameter("id", shipmentId).getResultList();
        return rows.stream().findFirst().map(r -> new Shipment((UUID) r[0], (String) r[1], (UUID) r[2], (UUID) r[3],
                (String) r[4], (String) r[5]));
    }

    /**
     * The LPNs of the cartons the customer refused on this shipment's delivery, upper-cased: its current carton outcomes
     * ({@code superseded_at IS NULL} - a correction replaces the driver's set, P6) that say REFUSED. Empty for a
     * shipment delivered whole or not delivered: only a delivery with exceptions has carton outcomes.
     */
    @SuppressWarnings("unchecked")
    public java.util.Set<String> refusedLpnsOf(UUID shipmentId) {
        return ((List<Object>) entityManager.createNativeQuery("""
                        SELECT upper(coalesce(p.lpn, l.lpn))
                          FROM fulfillment.shipment_carton_outcome o
                          JOIN fulfillment.package p ON p.id = o.package_id
                          LEFT JOIN fulfillment.pick_line l ON l.id = p.pick_line_id
                         WHERE o.shipment_id = :shipment AND o.superseded_at IS NULL AND o.outcome = 'REFUSED'
                           AND coalesce(p.lpn, l.lpn) IS NOT NULL""")
                .setParameter("shipment", shipmentId).getResultList()).stream().map(lpn -> (String) lpn)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** The order's DELIVERED shipments. */
    @SuppressWarnings("unchecked")
    public List<UUID> deliveredShipmentsOf(UUID orderId) {
        return ((List<Object>) entityManager.createNativeQuery("""
                        SELECT id FROM fulfillment.shipment WHERE order_id = :order AND status = 'DELIVERED'
                         ORDER BY id""")
                .setParameter("order", orderId).getResultList()).stream().map(id -> (UUID) id).toList();
    }

    /**
     * The cartons of the order {@code orderId} that left on these shipments, by LPN: the shipping cartons labelled on
     * them, each with what its pick line took - and only while that pick is the carton's last (review L4 of cluster 1).
     * A carton that came back on an earlier return receipt, went back into stock and was picked again (for another
     * order, or another shipment of this one) is that later pick's: counting it here would let a return receipt of the
     * first shipment take it back a second time.
     */
    @SuppressWarnings("unchecked")
    public List<Row> cartonsOn(UUID orderId, Collection<UUID> shipmentIds) {
        if (shipmentIds.isEmpty()) {
            return List.of();
        }
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT l.lpn, l.sku, l.lot_number, l.picked_qty, k.dispatch_location_code
                          FROM fulfillment.package p
                          JOIN fulfillment.pick_line l ON l.id = p.pick_line_id
                          JOIN fulfillment.pick k ON k.id = l.pick_id
                         WHERE k.order_id = :order AND p.shipment_id IN (:shipments) AND p.status = 'LABELED'
                           AND l.picked_qty > 0
                           AND NOT EXISTS (SELECT 1 FROM fulfillment.pick_line n
                                            WHERE n.lpn = l.lpn AND n.id <> l.id AND n.consumed_at > l.consumed_at)
                         ORDER BY l.lpn, l.id""")
                .setParameter("order", orderId).setParameter("shipments", shipmentIds).getResultList();
        return rows.stream()
                .map(r -> new Row((String) r[0], (String) r[1], (String) r[2], ((Number) r[3]).intValue(),
                        (String) r[4]))
                .distinct()
                .toList();
    }
}
