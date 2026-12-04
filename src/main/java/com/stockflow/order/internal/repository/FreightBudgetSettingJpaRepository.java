package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.FreightBudgetSettingJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;

/**
 * The one row of the vehicle budget parameters (VC-14). {@link #lockSingle} is the first read of an update: two Sales
 * Managers saving at once queue on the row, and the second then sees the first's version and is refused
 * ({@code OPTIMISTIC_LOCK}, HOP-DONG-API §3.2), rather than both writing a log row from the same "before".
 */
public interface FreightBudgetSettingJpaRepository extends JpaRepository<FreightBudgetSettingJpaEntity, Short> {

    /** The row, unlocked. */
    @Query("select s from FreightBudgetSettingJpaEntity s where s.id = 1")
    Optional<FreightBudgetSettingJpaEntity> findSingle();

    /**
     * The row under {@code SELECT ... FOR UPDATE}. Call it before anything else of the transaction reads the row: a row
     * already in the persistence context would come back as it was read, not as the lock found it.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from FreightBudgetSettingJpaEntity s where s.id = 1")
    Optional<FreightBudgetSettingJpaEntity> lockSingle();
}
