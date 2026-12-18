package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.entity.RouteChangeRequestJpaEntity;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

/** The route change requests (V20270421000400). */
public interface RouteChangeRequestJpaRepository extends BaseJpaRepository<RouteChangeRequestJpaEntity> {

    /** One change with its lines, in one statement. */
    @Query("select distinct c from RouteChangeRequestJpaEntity c left join fetch c.lines where c.id = :id")
    Optional<RouteChangeRequestJpaEntity> findWithLines(@Param("id") UUID id);

    /** Whether the pricing request has a change still waiting ({@code uk_route_change_request_open}). */
    @Query("select count(c) > 0 from RouteChangeRequestJpaEntity c where c.pricingRequestId = :requestId "
            + "and c.status in ('REQUESTED', 'AWAITING_APPROVAL')")
    boolean openExists(@Param("requestId") UUID requestId);
}
