package com.stockflow.inventory.internal.repository;

import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * WF-05 redelivery (team decision 2026-12-02): cartons a carrier brought back for a reason Sales decide, waiting
 * AVAILABLE in the dispatch area they left from, with the return receipt and order they came back on - read from the
 * carton's own ledger: its latest {@code GOODS_RECEIPT} line ({@code CartonReturnService.receive}, which names the order
 * on it). Inventory's tables only. Nothing of them is put away (team decision 2026-12-03): they wait to be delivered
 * again ({@code OwnReturnedCartons}), or go into quarantine.
 */
@Component
public class DispatchReturnQueries {

    private final EntityManager entityManager;

    DispatchReturnQueries(EntityManager entityManager) {
        this.entityManager = entityManager;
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
