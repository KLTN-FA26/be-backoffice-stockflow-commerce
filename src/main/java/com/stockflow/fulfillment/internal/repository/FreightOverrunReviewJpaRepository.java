package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.FreightOverrunReviewJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Freight overrun reviews (VC-12; V20270204000410). */
public interface FreightOverrunReviewJpaRepository extends BaseJpaRepository<FreightOverrunReviewJpaEntity> {

    /** The review, its row locked: a decision is taken under it, so two approvers queue up (F6-F8). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from FreightOverrunReviewJpaEntity r where r.id = :id")
    Optional<FreightOverrunReviewJpaEntity> lockById(@Param("id") UUID id);

    Optional<FreightOverrunReviewJpaEntity> findByRequestId(UUID requestId);

    /** The review of the load waiting for a decision, if any (at most one: uk_freight_overrun_review_pending). */
    @Query("select r from FreightOverrunReviewJpaEntity r where r.loadId = :loadId "
            + "and r.status = com.stockflow.fulfillment.internal.domain.FreightOverrunReview.Status.REQUESTED")
    Optional<FreightOverrunReviewJpaEntity> findPending(@Param("loadId") UUID loadId);

    /**
     * The approved reviews of the load with this carrier and this trip budget: those that may cover a booking
     * ({@code FreightOverrunRule#covers} decides on the price).
     */
    @Query("select r from FreightOverrunReviewJpaEntity r where r.loadId = :loadId and r.carrierId = :carrierId "
            + "and r.freightBudget = :budget "
            + "and r.status = com.stockflow.fulfillment.internal.domain.FreightOverrunReview.Status.APPROVED "
            + "order by r.priceExclVat, r.id")
    List<FreightOverrunReviewJpaEntity> findUsable(@Param("loadId") UUID loadId, @Param("carrierId") UUID carrierId,
                                                   @Param("budget") BigDecimal budget);

    /** Every review of the load, newest first. */
    List<FreightOverrunReviewJpaEntity> findByLoadIdOrderByRequestedAtDescIdDesc(UUID loadId);
}
