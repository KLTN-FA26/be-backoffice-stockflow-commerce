package com.stockflow.inventory.internal.repository;

import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * WF-05 redelivery (team decision 2026-12-02): cartons a carrier brought back for a reason Sales decide, waiting
 * AVAILABLE in the dispatch area they left from, with the return receipt and order they came back on - read from the
 * carton's own ledger: its latest {@code GOODS_RECEIPT} line ({@code CartonReturnService.receive}, which names the order
 * on it). Inventory's tables only; the order's status is asked of the order module ({@code HeldOrders}).
 */
@Component
public class DispatchReturnQueries {

    /**
     * A carton in stock, AVAILABLE, with the return receipt it last came back on.
     *
     * @param locationCode where it stands now - the caller checks it is still a dispatch area
     */
    public record ReturnedCarton(UUID stockPackageId, String lpn, String sku, String lotNumber, int quantity,
                                 String locationCode, UUID returnReceiptId, UUID orderId, String orderNumber) {
    }

    private final EntityManager entityManager;

    DispatchReturnQueries(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    /**
     * Of {@code stockPackageIds}, those in stock AVAILABLE, held for nobody (a carton allocated to its order's
     * redelivery is the pick's, not a putaway's), whose latest return receipt line names an order; one row each,
     * ordered by LPN.
     */
    @SuppressWarnings("unchecked")
    public List<ReturnedCarton> returnedCartons(Collection<UUID> stockPackageIds) {
        if (stockPackageIds == null || stockPackageIds.isEmpty()) {
            return List.of();
        }
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT r.id, r.lpn, r.sku, r.lot_number, r.nominal_qty, r.location_code, r.reference_id,
                               r.order_id, r.order_number
                          FROM (SELECT DISTINCT ON (p.id) p.id, p.lpn, i.sku, m.lot_number, p.nominal_qty,
                                       p.location_code, m.reference_id, m.order_id, m.order_number
                                  FROM inventory.stock_package p
                                  JOIN inventory.inventory_items i ON i.id = p.inventory_item_id
                                  JOIN inventory.stock_movement m ON m.stock_package_id = p.id
                                       AND m.reference_type = 'GOODS_RECEIPT' AND m.movement_type = 'RECEIPT'
                                 WHERE p.id IN (:ids) AND p.status = 'IN_STOCK' AND p.stock_status = 'AVAILABLE'
                                   AND NOT EXISTS (SELECT 1 FROM inventory.stock_reservation a
                                                    WHERE a.stock_package_id = p.id AND a.status = 'HELD')
                                 ORDER BY p.id, m.occurred_at DESC, m.id DESC) r
                         WHERE r.order_id IS NOT NULL
                         ORDER BY r.lpn""")
                .setParameter("ids", stockPackageIds).getResultList();
        return rows.stream().map(r -> new ReturnedCarton((UUID) r[0], (String) r[1], (String) r[2], (String) r[3],
                ((Number) r[4]).intValue(), (String) r[5], (UUID) r[6], (UUID) r[7], (String) r[8])).toList();
    }

    /**
     * The cartons that came back for order {@code orderId}: in stock, AVAILABLE, held for nobody, whose latest return
     * receipt line names that order - wherever they stand now; the caller keeps those in a dispatch area. Ids only.
     */
    @SuppressWarnings("unchecked")
    public List<UUID> returnedFor(UUID orderId) {
        List<Object> rows = entityManager.createNativeQuery("""
                        SELECT r.id
                          FROM (SELECT DISTINCT ON (p.id) p.id, m.order_id
                                  FROM inventory.stock_package p
                                  JOIN inventory.stock_movement m ON m.stock_package_id = p.id
                                       AND m.reference_type = 'GOODS_RECEIPT' AND m.movement_type = 'RECEIPT'
                                 WHERE p.status = 'IN_STOCK' AND p.stock_status = 'AVAILABLE'
                                   AND EXISTS (SELECT 1 FROM inventory.stock_movement o
                                                WHERE o.stock_package_id = p.id AND o.reference_type = 'GOODS_RECEIPT'
                                                  AND o.order_id = :order)
                                   AND NOT EXISTS (SELECT 1 FROM inventory.stock_reservation a
                                                    WHERE a.stock_package_id = p.id AND a.status = 'HELD')
                                 ORDER BY p.id, m.occurred_at DESC, m.id DESC) r
                         WHERE r.order_id = :order""")
                .setParameter("order", orderId).getResultList();
        return rows.stream().map(id -> (UUID) id).toList();
    }
}
