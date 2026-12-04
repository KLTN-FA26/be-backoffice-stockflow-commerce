package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.FreightDistancePolicyJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;
import java.util.UUID;

/**
 * The versions of the shipping fee policy (pricing plan 2026-12-03 section 2.3). The highest {@code version_no} is in
 * force; the migration seeds version 1 and nothing deletes a version.
 */
public interface FreightDistancePolicyJpaRepository extends JpaRepository<FreightDistancePolicyJpaEntity, UUID> {

    /** The version in force. */
    Optional<FreightDistancePolicyJpaEntity> findFirstByOrderByVersionNoDesc();

    /**
     * The version in force under {@code SELECT ... FOR UPDATE}: the first read of a save. Two Sales Managers saving at
     * once queue here; the second then reads the highest version again ({@link #latestVersionNo}, a fresh statement,
     * which under READ COMMITTED sees the first's commit) and is refused as stale.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<FreightDistancePolicyJpaEntity> findTopByOrderByVersionNoDesc();

    /** The highest version number, read by its own statement. */
    @Query(value = "SELECT max(version_no) FROM ordering.freight_distance_policy", nativeQuery = true)
    int latestVersionNo();

    /** The versions, newest first: the change log. */
    Page<FreightDistancePolicyJpaEntity> findAllByOrderByVersionNoDesc(Pageable page);
}
