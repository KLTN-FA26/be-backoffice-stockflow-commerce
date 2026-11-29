package com.stockflow.inventory.internal.repository;

import com.stockflow.common.domain.Sku;
import com.stockflow.common.persistence.IdLists;
import com.stockflow.inventory.internal.domain.ReservationId;
import com.stockflow.inventory.internal.domain.SkuReservation;
import com.stockflow.inventory.internal.domain.SkuReservationRepository;
import com.stockflow.inventory.internal.entity.ReservationJpaEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Adapter for {@link SkuReservationRepository}. The locking reads lock the rows with a plain
 * {@code SELECT ... FOR UPDATE} first and then refresh the entities, for the reason
 * {@code StockPackageRepositoryAdapter#findAllByIdForUpdate} gives: a locking JPQL query hands back whatever copy the
 * persistence context already holds, and the decision taken under the lock would run on pre-lock state.
 */
@Repository
class SkuReservationRepositoryAdapter implements SkuReservationRepository {

    private final SkuReservationJpaRepository jpa;
    private final EntityManager entityManager;

    SkuReservationRepositoryAdapter(SkuReservationJpaRepository jpa, EntityManager entityManager) {
        this.jpa = jpa;
        this.entityManager = entityManager;
    }

    @Override
    public boolean exists(ReservationId reservationId) {
        return jpa.existsSoft(reservationId.value());
    }

    @Override
    public Optional<SkuReservation> findById(ReservationId reservationId) {
        return jpa.findSoft(List.of(reservationId.value())).stream().findFirst()
                .map(SkuReservationRepositoryAdapter::toDomain);
    }

    @Override
    public Optional<SkuReservation> findByIdForUpdate(ReservationId reservationId) {
        return lock("select id from inventory.stock_reservation where id = :key and stock_package_id is null for update",
                reservationId.value()).stream().findFirst();
    }

    @Override
    public List<SkuReservation> findHeldForRequest(UUID rootRequestId) {
        return jpa.findHeldForRequest(rootRequestId).stream().map(SkuReservationRepositoryAdapter::toDomain).toList();
    }

    @Override
    public List<SkuReservation> findHeldForOrderForUpdate(UUID orderId) {
        return lock("""
                select id from inventory.stock_reservation
                 where order_id = :key and stock_package_id is null and status = 'HELD'
                 order by sku, id for update
                """, orderId).stream().filter(r -> r.status().isActive()).toList();
    }

    @Override
    public List<SkuReservation> findHeldForOrder(UUID orderId) {
        return jpa.findHeldForOrder(orderId).stream().map(SkuReservationRepositoryAdapter::toDomain).toList();
    }

    @Override
    public List<SkuReservation> findHeldAt(String sku, String warehouseCode) {
        return jpa.findHeldAt(sku, warehouseCode).stream().map(SkuReservationRepositoryAdapter::toDomain).toList();
    }

    @Override
    public boolean anyLapsedForOrder(UUID orderId) {
        return !entityManager.createNativeQuery("""
                        select 1 from inventory.stock_reservation
                         where order_id = :orderId and stock_package_id is null and status in ('EXPIRED', 'RELEASED')
                           and warehouse_code is null
                         limit 1
                        """)
                .setParameter("orderId", orderId).getResultList().isEmpty();
    }

    @Override
    public Map<String, Long> heldBySku(Collection<String> skus) {
        if (skus.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> held = new HashMap<>();
        jpa.heldBySku(skus).forEach(row -> held.put(row.getSku(), row.getQuantity()));
        return held;
    }

    @Override
    public Map<String, Long> heldBySkuAt(String sku) {
        Map<String, Long> held = new HashMap<>();
        heldCartonsOf(sku).stream().filter(row -> row.warehouseCode() != null)
                .forEach(row -> held.merge(row.warehouseCode(), row.units(), Long::sum));
        return held;
    }

    @Override
    public List<HeldCartons> heldCartonsOf(String sku) {
        return heldCartonsBySku(List.of(sku)).getOrDefault(sku, List.of());
    }

    @Override
    public Map<String, List<HeldCartons>> heldCartonsBySku(Collection<String> skus) {
        if (skus.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        select sku, warehouse_code, units_per_carton, sum(cartons) from inventory.stock_reservation
                         where sku in (:skus) and stock_package_id is null and status = 'HELD'
                         group by sku, warehouse_code, units_per_carton
                        """)
                .setParameter("skus", skus).getResultList();
        Map<String, List<HeldCartons>> held = new HashMap<>();
        rows.forEach(row -> held.computeIfAbsent((String) row[0], sku -> new ArrayList<>()).add(new HeldCartons(
                (String) row[1], ((Number) row[2]).intValue(), ((Number) row[3]).longValue())));
        return held;
    }

    /**
     * Chunked: {@code findSoft} is JPQL, which binds one parameter per id, and the driver takes 65,535 at most; a caller
     * may ask about every hold of every order in progress at once (review N-4, R2-2).
     */
    @Override
    public List<SkuReservation> findAll(Collection<UUID> reservationIds) {
        List<SkuReservation> found = new ArrayList<>();
        for (List<UUID> chunk : IdLists.chunks(reservationIds)) {
            jpa.findSoft(chunk).forEach(entity -> found.add(toDomain(entity)));
        }
        return found;
    }

    @Override
    public SkuReservation save(SkuReservation reservation) {
        Optional<ReservationJpaEntity> existing = jpa.findById(reservation.id().value());
        if (existing.isPresent()) {
            ReservationJpaEntity managed = existing.get();
            if (managed.getStockPackageOrNull() != null) {
                throw new IllegalStateException("Reservation %s is an allocation of a carton".formatted(reservation.id()));
            }
            managed.apply(reservation.status(), reservation.releaseReason(), reservation.closedAt());
            return toDomain(jpa.save(managed));
        }
        return toDomain(jpa.save(new ReservationJpaEntity(reservation.id().value(), reservation.sku().code(),
                reservation.orderId(), reservation.rootRequestId(), reservation.requestId(),
                reservation.cartons(), reservation.unitsPerCarton(), reservation.reservedAt(),
                reservation.status(), reservation.releaseReason(), reservation.closedAt(), null)
                .heldAt(reservation.warehouseCode())));
    }

    @Override
    public void flush() {
        jpa.flush();
    }

    private List<SkuReservation> lock(String sql, UUID key) {
        @SuppressWarnings("unchecked")
        List<UUID> ids = entityManager.createNativeQuery(sql).setParameter("key", key).getResultList();
        return refreshed(ids);
    }

    private List<SkuReservation> refreshed(List<UUID> ids) {
        return ids.stream().map(id -> entityManager.find(ReservationJpaEntity.class, id))
                .filter(Objects::nonNull)
                .map(entity -> {
                    entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
                    return toDomain(entity);
                })
                .toList();
    }

    static SkuReservation toDomain(ReservationJpaEntity e) {
        return new SkuReservation(new ReservationId(e.getId()), new Sku(e.getSku()), e.getOrderId(),
                e.getRootRequestId(), e.getRequestId(), e.getCartons(), e.getUnitsPerCarton(), e.getReservedAt(),
                e.getStatus(), e.getReleaseReason(), e.getClosedAt(), e.getWarehouseCode());
    }
}
