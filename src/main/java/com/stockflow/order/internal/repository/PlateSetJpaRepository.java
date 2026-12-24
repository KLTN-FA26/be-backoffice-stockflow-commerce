package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.entity.PlateSetJpaEntity;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

/**
 * The plate sets (KE-HOACH 3.11). Every writer takes {@link #lockKey} {@code plate-set:<sku>} for each SKU of the set,
 * sorted, before the set's row {@code FOR UPDATE} ({@link PlateSetLocks}, which refreshes under the lock; there is no
 * {@code @Lock} query here, because one would return the copy the persistence context already holds - SOAT-CODE-2 #7):
 * the deferred {@code tg_plate_set_sku_unique_live} takes the same advisory lock at commit, so a writer holding the row
 * without it would lock against another the other way round (KE-HOACH 5.2).
 */
public interface PlateSetJpaRepository extends BaseJpaRepository<PlateSetJpaEntity> {

    /** The print methods any set prints with: the list reads their limits once each. */
    @Query("select distinct s.methodCode from PlateSetJpaEntity s")
    List<String> methodCodes();

    /** {@code pg_advisory_xact_lock} of {@code key}; wrapped in a sub-select because the function returns void. */
    @Query(value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))) AS locked",
            nativeQuery = true)
    Integer lockKey(@Param("key") String key);

    /** {@link #lockKey} shared: any number of readers together, none beside the holder of the exclusive lock. */
    @Query(value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock_shared(hashtextextended(:key, 0))) AS locked",
            nativeQuery = true)
    Integer lockKeyShared(@Param("key") String key);
}
