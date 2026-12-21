package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.OrderJpaEntity;

import com.stockflow.common.security.ScopedJpaRepository;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Spring Data repository for orders. Package-private; the module uses the domain port.
 *
 * <p>It extends {@link ScopedJpaRepository} because {@code OrderJpaEntity} is a
 * {@link com.stockflow.common.security.ScopedEntity}: an order belongs to a customer, and a
 * customer must never see another customer's orders through an endpoint they are otherwise
 * entitled to call.</p>
 *
 * <p>The queries fetch-join {@code lines} but not {@code lines.reservationIds}: Hibernate cannot
 * fetch two collection levels in one query without a cartesian product, and the element collection
 * is EAGER, so it is loaded per line by id — a handful of primary-key lookups, batched.</p>
 */
interface OrderJpaRepository extends ScopedJpaRepository<OrderJpaEntity> {

    /**
     * Supplies the attribute names the data-scope filter needs. See {@link ScopedJpaRepository}.
     *
     * <p>Everything reached through {@code findAllInScope} / {@code findByIdInScope} is filtered to
     * the rows the caller may see. The hand-written queries below are deliberately <b>not</b>: they
     * are id lookups used by the write path, where the caller already holds the id it was given, and
     * by listeners running outside any request. A list endpoint must use the scoped methods -
     * {@code ArchitectureTest} enforces that.</p>
     */
    @Override
    default OrderJpaEntity scopePrototype() {
        return OrderJpaEntity.SCOPE_PROTOTYPE;
    }

    @Query("""
            select distinct o from OrderJpaEntity o
            left join fetch o.lines
            where o.id = :id
            """)
    Optional<OrderJpaEntity> findByIdWithLines(@Param("id") UUID id);

    @Query("""
            select distinct o from OrderJpaEntity o
            left join fetch o.lines
            where o.id in :ids
            """)
    List<OrderJpaEntity> findAllByIdWithLines(@Param("ids") Collection<UUID> ids);

    /** The warehouse of each order named that has one: {@code [id, warehouseId]} pairs, nothing else read. */
    @Query("select o.id, o.warehouseId from OrderJpaEntity o where o.id in :ids and o.warehouseId is not null")
    List<Object[]> warehouseIdsOf(@Param("ids") Collection<UUID> ids);

    /** Fills the fee lines of the orders already read: a second fetch, as lines and fees are two bags. */
    @Query("select distinct o from OrderJpaEntity o left join fetch o.fees where o.id in :ids")
    List<OrderJpaEntity> fetchFees(@Param("ids") Collection<UUID> ids);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "3000"))
    @Query("select o from OrderJpaEntity o where o.id = :id")
    Optional<OrderJpaEntity> findByIdForUpdate(@Param("id") UUID id);

    @Query("""
            select distinct o from OrderJpaEntity o
            left join fetch o.lines
            where o.requestId = :requestId
            """)
    Optional<OrderJpaEntity> findByRequestIdWithLines(@Param("requestId") UUID requestId);

    @Query("""
            select distinct o from OrderJpaEntity o
            left join fetch o.lines
            where o.customerId = :customerId
            order by o.placedAt desc
            """)
    List<OrderJpaEntity> findByCustomerIdWithLines(@Param("customerId") UUID customerId);

    /**
     * Stamps these orders as changed at {@code at}, for news that is not in the order row (a payment, a shipment, a
     * return): auditing only stamps a row Hibernate finds dirty. A bulk statement, so it neither reads the order nor
     * moves its optimistic-lock version - a user saving the order meanwhile is not turned away by it - and it never
     * moves the stamp back. A copy of the order already in the persistence context keeps its old stamp until it is read
     * again.
     */
    @Modifying
    @Query("""
            update OrderJpaEntity o set o.lastModifiedAt = :at
            where o.id in :ids and (o.lastModifiedAt is null or o.lastModifiedAt < :at)
            """)
    int touch(@Param("ids") Collection<UUID> ids, @Param("at") java.time.Instant at);

    @Query("select new com.stockflow.order.api.OrderHoldState(o.id, o.status, o.holdReason, o.allowPartialShipment) "
            + "from OrderJpaEntity o where o.id in :ids")
    List<com.stockflow.order.api.OrderHoldState> holdStates(@Param("ids") java.util.Collection<UUID> ids);

    /** {@code [orderId, lineCount]} per order, for a list that shows how many lines each order has. */
    @Query("""
            select l.order.id, count(l) from OrderLineJpaEntity l
            where l.order.id in :orderIds
            group by l.order.id
            """)
    List<Object[]> countLinesByOrder(@Param("orderIds") Collection<UUID> orderIds);

    /** {@code [orderId, lineId, sku, quantity, designSnapshotId]} of these orders' lines, for a list showing them. */
    @Query("""
            select l.order.id, l.id, l.sku, l.quantity, l.designSnapshotId from OrderLineJpaEntity l
            where l.order.id in :orderIds
            order by l.order.id, l.id
            """)
    List<Object[]> findLineRowsByOrder(@Param("orderIds") Collection<UUID> orderIds);
}
