package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.IdLists;
import com.stockflow.order.internal.domain.ReleaseDestinations;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** {@link ReleaseDestinations} over {@code ordering.order_release_destination}, one row per order. */
@Repository
class ReleaseDestinationsAdapter implements ReleaseDestinations {

    private final EntityManager entityManager;

    ReleaseDestinationsAdapter(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public void record(UUID orderId, String stagingLocationCode, UUID chosenBy, Instant chosenAt) {
        entityManager.createNativeQuery("""
                        INSERT INTO ordering.order_release_destination (order_id, destination, staging_location_code,
                                                                        chosen_at, chosen_by)
                        VALUES (:order, :destination, :staging, :at, :by)
                        ON CONFLICT (order_id) DO UPDATE SET destination = EXCLUDED.destination,
                            staging_location_code = EXCLUDED.staging_location_code, chosen_at = EXCLUDED.chosen_at,
                            chosen_by = EXCLUDED.chosen_by""")
                .setParameter("order", orderId)
                .setParameter("destination", stagingLocationCode == null ? "DISPATCH" : "STAGING")
                .setParameter("staging", stagingLocationCode)
                .setParameter("at", Timestamp.from(chosenAt)).setParameter("by", chosenBy)
                .executeUpdate();
    }

    @Override
    public Map<UUID, String> stagingAreasOf(Collection<UUID> orderIds) {
        Map<UUID, String> areas = new HashMap<>();
        if (orderIds.isEmpty()) {
            return areas;
        }
        // One uuid[] parameter, never one per id (the driver takes 65,535 at most).
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT d.order_id, d.staging_location_code FROM ordering.order_release_destination d
                          JOIN (SELECT DISTINCT unnest(CAST(:orders AS uuid[])) AS id) asked ON asked.id = d.order_id
                         WHERE d.destination = 'STAGING'""")
                .setParameter("orders", IdLists.uuidArray(orderIds)).getResultList();
        rows.forEach(row -> areas.put((UUID) row[0], (String) row[1]));
        return areas;
    }
}
