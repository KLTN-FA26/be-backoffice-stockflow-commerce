package com.stockflow.customer.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.customer.api.PaymentMilestone;
import com.stockflow.customer.internal.entity.PaymentScheduleJpaEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface PaymentScheduleJpaRepository extends BaseJpaRepository<PaymentScheduleJpaEntity> {

    /**
     * Awaiting accounting (15 BR-12): an installment after delivery and nobody's approval - the rule of
     * {@code DefaultPaymentSchedule.awaitingApproval()}, as a predicate.
     */
    String AWAITING = "(s.approvedBy is null and exists (select i.seq from PaymentScheduleJpaEntity a "
            + "join a.installments i where a.id = s.id and i.milestone = :after))";
    String NEWEST_FIRST = " order by coalesce(s.lastModifiedAt, s.createdAt) desc, s.id desc";

    Optional<PaymentScheduleJpaEntity> findByCustomerId(UUID customerId);

    @Query(value = "select s.id from PaymentScheduleJpaEntity s where " + AWAITING + NEWEST_FIRST,
            countQuery = "select count(s) from PaymentScheduleJpaEntity s where " + AWAITING)
    Page<UUID> findAwaitingIds(@Param("after") PaymentMilestone after, Pageable pageable);

    @Query(value = "select s.id from PaymentScheduleJpaEntity s where s.customerId in :customerIds and " + AWAITING
            + NEWEST_FIRST,
            countQuery = "select count(s) from PaymentScheduleJpaEntity s where s.customerId in :customerIds and "
                    + AWAITING)
    Page<UUID> findAwaitingIdsOf(@Param("after") PaymentMilestone after,
                                 @Param("customerIds") Collection<UUID> customerIds, Pageable pageable);

    @Query(value = "select s.id from PaymentScheduleJpaEntity s where not " + AWAITING + NEWEST_FIRST,
            countQuery = "select count(s) from PaymentScheduleJpaEntity s where not " + AWAITING)
    Page<UUID> findSettledIds(@Param("after") PaymentMilestone after, Pageable pageable);

    @Query(value = "select s.id from PaymentScheduleJpaEntity s where s.customerId in :customerIds and not "
            + AWAITING + NEWEST_FIRST,
            countQuery = "select count(s) from PaymentScheduleJpaEntity s where s.customerId in :customerIds and not "
                    + AWAITING)
    Page<UUID> findSettledIdsOf(@Param("after") PaymentMilestone after,
                                @Param("customerIds") Collection<UUID> customerIds, Pageable pageable);

    @Query(value = "select s.id from PaymentScheduleJpaEntity s" + NEWEST_FIRST,
            countQuery = "select count(s) from PaymentScheduleJpaEntity s")
    Page<UUID> findAllIds(Pageable pageable);

    @Query(value = "select s.id from PaymentScheduleJpaEntity s where s.customerId in :customerIds" + NEWEST_FIRST,
            countQuery = "select count(s) from PaymentScheduleJpaEntity s where s.customerId in :customerIds")
    Page<UUID> findAllIdsOf(@Param("customerIds") Collection<UUID> customerIds, Pageable pageable);

    /** The schedules with their installments in one statement (the element collection is otherwise one per row). */
    @Query("select distinct s from PaymentScheduleJpaEntity s left join fetch s.installments where s.id in :ids")
    List<PaymentScheduleJpaEntity> findAllWithInstallments(@Param("ids") Collection<UUID> ids);
}
