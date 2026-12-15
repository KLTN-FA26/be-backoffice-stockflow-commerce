package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.PlateSetJpaEntity;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The plate sets' rows {@code FOR UPDATE}, refreshed (SOAT-CODE-2 #7). A Spring Data query with
 * {@code @Lock(PESSIMISTIC_WRITE)} locks the rows, but it hands back the copy the persistence context already holds:
 * a set read earlier in the transaction - a production order screen, the usage, a first look at the PARTIAL bases -
 * came back with the state from before the lock, so two transactions serialised on the row and the second still
 * acted on what the first had changed (made the set again, or saved an old version and failed). Here one native
 * {@code FOR UPDATE} locks the rows in id order before any entity is loaded, and each entity is then refreshed under
 * the lock, as {@code StockPackageRepositoryAdapter.findAllByIdForUpdate} does for cartons.
 *
 * <p>The native query flushes this transaction's pending changes first, so a set saved earlier in the transaction is
 * refreshed to what was saved. Callers take the advisory locks {@code plate-set:<sku>} first
 * ({@link PlateSetJpaRepository#lockKey}).</p>
 */
@Repository
public class PlateSetLocks {

    private final EntityManager entityManager;

    PlateSetLocks(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    /** The sets under {@code FOR UPDATE}, in id order, each once, as stored now. */
    public List<PlateSetJpaEntity> findAllByIdForUpdate(Collection<UUID> ids) {
        List<UUID> wanted = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (wanted.isEmpty()) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        List<UUID> locked = entityManager.createNativeQuery(
                        "SELECT id FROM ordering.plate_set WHERE id IN (:ids) ORDER BY id FOR UPDATE")
                .setParameter("ids", wanted).getResultList();
        return locked.stream().map(id -> {
            PlateSetJpaEntity entity = entityManager.find(PlateSetJpaEntity.class, id);
            entityManager.refresh(entity);
            return entity;
        }).toList();
    }

    /** One set under {@code FOR UPDATE}, as stored now. */
    public Optional<PlateSetJpaEntity> findByIdForUpdate(UUID id) {
        return findAllByIdForUpdate(List.of(id)).stream().findFirst();
    }
}
