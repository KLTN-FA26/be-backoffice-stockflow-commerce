package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.entity.OrderHoldJpaEntity;
import java.util.Optional;
import java.util.UUID;

public interface OrderHoldJpaRepository extends BaseJpaRepository<OrderHoldJpaEntity> {
    /** The hold the order stands on: open and not suspended (uk_order_active_hold). */
    Optional<OrderHoldJpaEntity> findFirstByOrderIdAndResolvedAtIsNullAndSuspendedAtIsNullOrderByRaisedAtDesc(
            UUID orderId);

    /** Any open hold, suspended ones included, the newest first. */
    Optional<OrderHoldJpaEntity> findFirstByOrderIdAndResolvedAtIsNullOrderByRaisedAtDesc(UUID orderId);

    /** Every hold still open on the order, the newest first: with a DELIVERY_FAILED hold, the others are suspended. */
    java.util.List<OrderHoldJpaEntity> findByOrderIdAndResolvedAtIsNullOrderByRaisedAtDesc(UUID orderId);
}
