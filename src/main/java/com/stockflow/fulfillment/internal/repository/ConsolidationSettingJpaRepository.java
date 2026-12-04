package com.stockflow.fulfillment.internal.repository;

import com.stockflow.fulfillment.internal.entity.ConsolidationSettingJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;

/**
 * The one row of the consolidation switch (VC-13). {@link #lockSingle} is the first read of a switch: two saves at once
 * queue on the row and the second sees the first's version and is refused, rather than both logging a switch from the
 * same "before".
 */
public interface ConsolidationSettingJpaRepository extends JpaRepository<ConsolidationSettingJpaEntity, Short> {

    /** The row, unlocked. */
    @Query("select s from ConsolidationSettingJpaEntity s where s.id = 1")
    Optional<ConsolidationSettingJpaEntity> findSingle();

    /**
     * The row under {@code SELECT ... FOR UPDATE}. Call it before anything else of the transaction reads the row: a row
     * already in the persistence context would come back as it was read, not as the lock found it.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from ConsolidationSettingJpaEntity s where s.id = 1")
    Optional<ConsolidationSettingJpaEntity> lockSingle();
}
