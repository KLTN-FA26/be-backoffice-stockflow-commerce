package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.PricingRequestRouteJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** The route versions of the pricing requests (append-only, V20270421000100). */
public interface PricingRequestRouteJpaRepository extends JpaRepository<PricingRequestRouteJpaEntity, UUID> {

    /** Every version of the requests {@code requestIds} with its lines, oldest first. */
    @Query("select distinct r from PricingRequestRouteJpaEntity r left join fetch r.lines "
            + "where r.pricingRequestId in :requestIds order by r.routeNo")
    List<PricingRequestRouteJpaEntity> findAllOfRequests(@Param("requestIds") Collection<UUID> requestIds);
}
