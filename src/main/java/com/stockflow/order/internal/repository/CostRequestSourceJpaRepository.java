package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.entity.CostRequestSourceJpaEntity;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** The sources of the pricing requests (ADR-0021), always read for a set of requests in one statement. */
public interface CostRequestSourceJpaRepository extends BaseJpaRepository<CostRequestSourceJpaEntity> {

    /** The sources of {@code requestIds}, oldest first. */
    @Query("select s from CostRequestSourceJpaEntity s where s.costRequestId in :requestIds "
            + "order by s.requestedAt, s.id")
    List<CostRequestSourceJpaEntity> findOfRequests(@Param("requestIds") Collection<UUID> requestIds);

    /** The requests a quote request is a live source of. */
    @Query("select distinct s.costRequestId from CostRequestSourceJpaEntity s "
            + "where s.quoteRequestId = :quoteRequestId and s.withdrawnAt is null")
    List<UUID> requestsLiveForQuoteRequest(@Param("quoteRequestId") UUID quoteRequestId);

    /** The requests a quote is a live source of: drawn from a quote request, Sales' ask from it, a requote. */
    @Query("select distinct s.costRequestId from CostRequestSourceJpaEntity s "
            + "where s.quoteId = :quoteId and s.withdrawnAt is null")
    List<UUID> requestsLiveForQuote(@Param("quoteId") UUID quoteId);
}
