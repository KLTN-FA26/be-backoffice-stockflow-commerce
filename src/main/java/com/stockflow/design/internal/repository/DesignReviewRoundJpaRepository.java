package com.stockflow.design.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.design.internal.entity.DesignReviewRoundJpaEntity;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Spring Data repository for {@link DesignReviewRoundJpaEntity}: projects' review rounds. */
public interface DesignReviewRoundJpaRepository extends BaseJpaRepository<DesignReviewRoundJpaEntity> {

    /** The round, locked: every decision on one of its designs is counted under it (BR-20). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from DesignReviewRoundJpaEntity r where r.id = :id")
    Optional<DesignReviewRoundJpaEntity> lockById(@Param("id") UUID id);

    /**
     * The Production Coordinator's rounds, the one touched last first (SORT-COL-0303): those with a design Sales
     * forwarded (design-3d-print plan §11.1: the coordinator sees only what Sales passed on). {@code decided} narrows to
     * the rounds where no forwarded design waits for the coordinator any more ({@code true}) or where one still does
     * ({@code false}); null reads both.
     */
    @Query(value = "select r from DesignReviewRoundJpaEntity r where " + FORWARDED + " and (:decided is null "
            + "or (:decided = true and not " + WITH_COORDINATOR + ") or (:decided = false and " + WITH_COORDINATOR
            + ")) order by coalesce(r.lastModifiedAt, r.createdAt) desc, r.id desc",
            countQuery = "select count(r) from DesignReviewRoundJpaEntity r where " + FORWARDED
            + " and (:decided is null or (:decided = true and not " + WITH_COORDINATOR + ") or (:decided = false and "
            + WITH_COORDINATOR + "))")
    Page<DesignReviewRoundJpaEntity> list(@Param("decided") Boolean decided, Pageable page);

    /**
     * Sales' rounds (plan §11.2), the one touched last first: of every customer ({@code everyCustomer}), or of
     * {@code customerIds} - never empty, the caller answers an empty scope itself. {@code decided} narrows to the rounds
     * where no design waits for Sales any more ({@code true}) or where one still does ({@code false}); null reads both.
     */
    @Query(value = "select r from DesignReviewRoundJpaEntity r where (:everyCustomer = true or exists (select 1 from "
            + "DesignProjectJpaEntity p where p.id = r.projectId and p.customerId in :customerIds)) and (:decided is null "
            + "or (:decided = true and not " + WITH_SALES + ") or (:decided = false and " + WITH_SALES + ")) "
            + "order by coalesce(r.lastModifiedAt, r.createdAt) desc, r.id desc",
            countQuery = "select count(r) from DesignReviewRoundJpaEntity r where (:everyCustomer = true or exists ("
            + "select 1 from DesignProjectJpaEntity p where p.id = r.projectId and p.customerId in :customerIds)) "
            + "and (:decided is null or (:decided = true and not " + WITH_SALES + ") or (:decided = false and "
            + WITH_SALES + "))")
    Page<DesignReviewRoundJpaEntity> listForSales(@Param("everyCustomer") boolean everyCustomer,
                                                  @Param("customerIds") Collection<UUID> customerIds,
                                                  @Param("decided") Boolean decided, Pageable page);

    /** A design of the round Sales forwarded. */
    String FORWARDED = "exists (select 1 from DesignReviewRoundDesignJpaEntity f where f.roundId = r.id "
            + "and f.salesOutcome = 'FORWARDED')";
    /** A design of the round waits for the coordinator. */
    String WITH_COORDINATOR = "exists (select 1 from DesignReviewRoundDesignJpaEntity c where c.roundId = r.id "
            + "and c.salesOutcome = 'FORWARDED' and c.outcome is null)";
    /** A design of the round waits for Sales. */
    String WITH_SALES = "exists (select 1 from DesignReviewRoundDesignJpaEntity s where s.roundId = r.id "
            + "and s.salesOutcome is null and s.outcome is null)";
}
