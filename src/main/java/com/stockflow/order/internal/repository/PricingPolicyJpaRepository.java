package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.PricingPolicyJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;

/**
 * The one row of the company's markup pair and the cost flow's settings (ADR-0021). {@link #lockSingle} is the first
 * read of a save: two Sales Managers saving at once queue on the row, and the second sees the first's version and is
 * refused ({@code OPTIMISTIC_LOCK}) rather than both logging a change from the same "before".
 */
public interface PricingPolicyJpaRepository extends JpaRepository<PricingPolicyJpaEntity, Short> {

    /** The row, unlocked. */
    @Query("select p from PricingPolicyJpaEntity p where p.id = 1")
    Optional<PricingPolicyJpaEntity> findSingle();

    /** The row under {@code SELECT ... FOR UPDATE}. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from PricingPolicyJpaEntity p where p.id = 1")
    Optional<PricingPolicyJpaEntity> lockSingle();
}
