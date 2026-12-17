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

    /** What a quote request asked of a SKU on one request, and how that request was cancelled (null: not cancelled). */
    interface Asked {
        UUID getCustomerSkuId();

        String getCancelKind();

        Integer[] getCartons();

        /** The cartons, as a list. */
        default List<Integer> cartons() {
            Integer[] cartons = getCartons();
            return cartons == null ? List.of() : List.of(cartons);
        }

        default UUID customerSkuId() {
            return getCustomerSkuId();
        }

        default String cancelKind() {
            return getCancelKind();
        }
    }

    /**
     * Every source the quote request {@code quoteRequestId} ever had, newest first, with its request's SKU and cancel
     * kind - plain values, no entity read.
     */
    @Query("select r.customerSkuId as customerSkuId, r.cancelKind as cancelKind, s.cartons as cartons "
            + "from CostRequestSourceJpaEntity s, CostRequestJpaEntity r where r.id = s.costRequestId "
            + "and s.quoteRequestId = :quoteRequestId order by s.requestedAt desc, s.id desc")
    List<Asked> askedByQuoteRequest(@Param("quoteRequestId") UUID quoteRequestId);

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
