package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.entity.ReturnRequestJpaEntity;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface ReturnRequestJpaRepository extends BaseJpaRepository<ReturnRequestJpaEntity> {

    /**
     * Stamps the return as changed at {@code at}, for news that is not in its row (the cartons counted on a draft receipt:
     * WF-05, owner decision SORT-COL-0303 - the list is the return changed last first). As {@code OrderJpaRepository.touch}:
     * one statement, no read, the optimistic-lock version is left alone, and the stamp never moves back.
     */
    @org.springframework.data.jpa.repository.Modifying
    @Query("""
            update ReturnRequestJpaEntity r set r.lastModifiedAt = :at
            where r.id = :id and (r.lastModifiedAt is null or r.lastModifiedAt < :at)
            """)
    int touch(@Param("id") UUID id, @Param("at") Instant at);

    /** A scalar: the return itself is not loaded into the persistence context. */
    @Query("select r.orderId from ReturnRequestJpaEntity r where r.id = :id")
    Optional<UUID> findOrderIdOf(@Param("id") UUID id);

    /** Id and RMA number of each of the returns, as pairs: one statement for a page of cartons (audit r3 RAD-4). */
    @Query("select r.id, r.rmaNumber from ReturnRequestJpaEntity r where r.id in :ids")
    java.util.List<Object[]> findRmaNumbers(@Param("ids") java.util.Collection<UUID> ids);

    /** One return with its lines in one query: a command reads the whole aggregate, never line by line. */
    @Query("select distinct r from ReturnRequestJpaEntity r left join fetch r.lines where r.id = :id")
    Optional<ReturnRequestJpaEntity> findByIdWithLines(@Param("id") UUID id);

    /** The row lock only; the adapter refreshes and then reads the lines (see {@code ReturnRequestRepositoryAdapter}). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "3000"))
    @Query("select r from ReturnRequestJpaEntity r where r.id = :id")
    Optional<ReturnRequestJpaEntity> findByIdForUpdate(@Param("id") UUID id);

    @Query("select distinct r from ReturnRequestJpaEntity r left join fetch r.lines where r.requestId = :requestId")
    Optional<ReturnRequestJpaEntity> findByRequestIdWithLines(@Param("requestId") UUID requestId);

    /** Every return of an order with its lines, oldest first: a handful per order at most. */
    @Query("""
            select distinct r from ReturnRequestJpaEntity r left join fetch r.lines
            where r.orderId = :orderId order by r.requestedAt, r.id""")
    List<ReturnRequestJpaEntity> findByOrderIdWithLines(@Param("orderId") UUID orderId);

    @Query("""
            select r.id from ReturnRequestJpaEntity r
            where r.status = com.stockflow.order.internal.domain.ReturnStatus.AWAITING_RETURN and r.returnDeadline < :now
              and r.openDraftReceiptId is null
            order by r.returnDeadline, r.id""")
    List<UUID> awaitingReturnPast(@Param("now") Instant now, Pageable page);
}
