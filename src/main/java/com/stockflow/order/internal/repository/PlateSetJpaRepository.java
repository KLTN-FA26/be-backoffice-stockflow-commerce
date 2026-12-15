package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.entity.PlateSetJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The plate sets (KE-HOACH 3.11). Every writer takes {@link #lockKey} {@code plate-set:<sku>} for each SKU of the set,
 * sorted, before the set's row {@code FOR UPDATE} ({@link #findAllByIdForUpdate}, which refreshes): the deferred
 * {@code tg_plate_set_sku_unique_live} takes the same advisory lock at commit, so a writer holding the row without it
 * would lock against another the other way round (KE-HOACH 5.2).
 */
public interface PlateSetJpaRepository extends BaseJpaRepository<PlateSetJpaEntity> {

    /** The print methods any set prints with: the list reads their limits once each. */
    @Query("select distinct s.methodCode from PlateSetJpaEntity s")
    List<String> methodCodes();

    /** {@code pg_advisory_xact_lock} of {@code key}; wrapped in a sub-select because the function returns void. */
    @Query(value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))) AS locked",
            nativeQuery = true)
    Integer lockKey(@Param("key") String key);

    /** The sets under {@code FOR UPDATE}, in id order, each once. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from PlateSetJpaEntity s where s.id in :ids order by s.id")
    List<PlateSetJpaEntity> findAllByIdForUpdate(@Param("ids") Collection<UUID> ids);

    /** One set under {@code FOR UPDATE}. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from PlateSetJpaEntity s where s.id = :id")
    Optional<PlateSetJpaEntity> findByIdForUpdate(@Param("id") UUID id);

    /**
     * Of {@code ids}, the sets a later set was made again from (a remake naming it in {@code based_on_set_id}): one
     * already made again offers no remake cost (B2.8 T5, SOAT-CODE-5 F4).
     */
    @Query("select distinct s.basedOnSetId from PlateSetJpaEntity s where s.basedOnSetId in :ids and s.cause in "
            + "('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP', 'REMAKE_PRODUCER')")
    List<UUID> remadeFrom(@Param("ids") Collection<UUID> ids);
}
