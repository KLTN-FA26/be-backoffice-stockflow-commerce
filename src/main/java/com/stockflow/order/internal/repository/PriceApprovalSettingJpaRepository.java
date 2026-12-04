package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.PriceApprovalSettingJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;

/**
 * The one row of the price-approval threshold (Q6). {@link #lockSingle} is the first read of an update: two Sales
 * Managers saving at once queue on the row, and the second then sees the first's version and is refused
 * ({@code OPTIMISTIC_LOCK}), rather than both logging a change from the same "before".
 */
public interface PriceApprovalSettingJpaRepository extends JpaRepository<PriceApprovalSettingJpaEntity, Short> {

    /** The row, unlocked. */
    @Query("select s from PriceApprovalSettingJpaEntity s where s.id = 1")
    Optional<PriceApprovalSettingJpaEntity> findSingle();

    /** The row under {@code SELECT ... FOR UPDATE}; call it before anything else of the transaction reads the row. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from PriceApprovalSettingJpaEntity s where s.id = 1")
    Optional<PriceApprovalSettingJpaEntity> lockSingle();
}
