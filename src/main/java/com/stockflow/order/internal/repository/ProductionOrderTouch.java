package com.stockflow.order.internal.repository;

import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

/**
 * Stamps a production order as changed now, for news that reaches it by native SQL or in another table: a status passed
 * on the way to the last one, cartons received on its lines, a goods receipt opened or settled against it.
 *
 * <p>The production-order list is ordered by when each row last changed (owner decision SORT-COL-0303), and auditing
 * stamps {@code last_modified_at} only when Hibernate writes a column of the header row. A partial receipt that leaves
 * the status where it was, or a status written by the history's native statements, never reaches it, so the order
 * the warehouse just received into would stay where it was. Same idea as {@link OrderTouch}, one row, now (not the
 * time the fact carries), and a stamp that never moves back.</p>
 *
 * <p>Takes the row lock of an UPDATE for the rest of the caller's transaction: every caller already holds this row
 * ({@code ProductionOrderService.lockedWithOrder} order: sales order, then production order), so it waits for no one.</p>
 */
@Component
public class ProductionOrderTouch {

    private final EntityManager entityManager;
    private final Clock clock;

    ProductionOrderTouch(EntityManager entityManager, Clock clock) {
        this.entityManager = entityManager;
        this.clock = clock;
    }

    @Transactional
    public void touch(UUID productionOrderId) {
        entityManager.createNativeQuery("""
                        UPDATE ordering.production_order SET last_modified_at = :at
                         WHERE id = :id AND (last_modified_at IS NULL OR last_modified_at < :at)""")
                .setParameter("at", clock.instant())
                .setParameter("id", productionOrderId)
                .executeUpdate();
    }
}
