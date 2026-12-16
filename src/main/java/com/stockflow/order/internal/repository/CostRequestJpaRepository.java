package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.entity.CostRequestJpaEntity;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The pricing requests (ADR-0021). Every write reads the request {@code FOR UPDATE} after the SKU's
 * {@code cost-sheet:<sku>} advisory lock ({@link SkuCostSheetJpaRepository#lockKey}); the reminder job locks the rows
 * alone, never an advisory lock, and skips a row a writer holds ({@code SKIP LOCKED}): it locks many rows in due-time
 * order while writers lock theirs in id order, and waiting would let the two deadlock (SOAT-CODE-3 #9). A skipped row
 * is reminded on the job's next run.
 */
public interface CostRequestJpaRepository extends BaseJpaRepository<CostRequestJpaEntity> {

    /** Whose a request is and which SKU, as plain values (no entity enters the persistence context). */
    interface Head {
        UUID getCustomerId();

        String getSku();
    }

    /** The head of request {@code id}, unlocked: what Sales' cancellation checks and locks first. */
    @Query("select r.customerId as customerId, r.sku as sku from CostRequestJpaEntity r where r.id = :id")
    Optional<Head> headOf(@Param("id") UUID id);

    /** The SKU's OPEN request under {@code FOR UPDATE} (one at most: {@code uk_cost_request_open}). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from CostRequestJpaEntity r where r.customerSkuId = :customerSkuId and r.status = 'OPEN'")
    Optional<CostRequestJpaEntity> findOpenForUpdate(@Param("customerSkuId") UUID customerSkuId);

    /** One request under {@code FOR UPDATE}. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from CostRequestJpaEntity r where r.id = :id")
    Optional<CostRequestJpaEntity> findByIdForUpdate(@Param("id") UUID id);

    /** The SKUs of {@code ids}, unlocked: what a write locks first. */
    @Query("select r.sku from CostRequestJpaEntity r where r.id in :ids")
    List<String> skusOf(@Param("ids") Collection<UUID> ids);

    /** The OPEN requests among {@code ids} under {@code FOR UPDATE}, in id order. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from CostRequestJpaEntity r where r.id in :ids and r.status = 'OPEN' order by r.id")
    List<CostRequestJpaEntity> findOpenForUpdate(@Param("ids") Collection<UUID> ids);

    /**
     * The OPEN requests with a notice to send at {@code now}, earliest due first, under {@code FOR UPDATE}: the reminder
     * not sent and the due time within the lead ({@code soon} = now + lead) but not reached, or the overdue notice not
     * sent and the due time reached. A row another transaction holds is skipped (lock timeout -2 is Hibernate's
     * {@code SKIP LOCKED}).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
    @Query("select r from CostRequestJpaEntity r where r.status = 'OPEN' and ("
            + "(r.remindedAt is null and r.dueAt <= :soon and r.dueAt > :now) "
            + "or (r.overdueNotifiedAt is null and r.dueAt <= :now)) order by r.dueAt, r.id")
    List<CostRequestJpaEntity> findNoticesDueForUpdate(@Param("now") Instant now, @Param("soon") Instant soon,
                                                       Pageable page);
}
